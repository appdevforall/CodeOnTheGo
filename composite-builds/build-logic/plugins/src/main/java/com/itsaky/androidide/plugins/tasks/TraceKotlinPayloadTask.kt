package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/**
 * Not part of any build: traces both dexed parts of the Kotlin payload against a debug APK. The app's
 * class jars are TraceReferences' targets; what they leave missing is looked up in the APK's dex (the
 * desugared library's j$ classes live only there). Fails when a missing class or member is in one of
 * [KotlinPayloadTrace.OWN_PACKAGES]; the rest (the compiler's optional dependencies) goes to the report.
 */
abstract class TraceKotlinPayloadTask : DefaultTask() {
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val stableDexJar: RegularFileProperty

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val volatileDexJar: RegularFileProperty

	/** The debug app's runtime classes. */
	@get:Classpath
	abstract val appJars: ConfigurableFileCollection

	/** The APK, or a directory that holds exactly one (the variant's APK output). */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val apkFiles: ConfigurableFileCollection

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val libraryJar: RegularFileProperty

	/** See [KotlinPayloadKeyTask.d8Jar]. */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val d8Jar: ConfigurableFileCollection

	@get:OutputFile
	abstract val reportFile: RegularFileProperty

	@get:Inject
	abstract val execOperations: ExecOperations

	@TaskAction
	fun trace() {
		val d8 = KotlinPayloadKeyTask.requireD8(d8Jar)
		if (!KotlinPayloadArchive.hasEntry(d8, KotlinPayloadArchive.TRACE_REFERENCES)) {
			throw GradleException("TraceReferences is not in $d8")
		}
		val argFile = temporaryDir.resolve("trace.args")
		argFile.writeText(
			buildList {
				add("--check")
				add("--lib")
				add(libraryJar.get().asFile.absolutePath)
				add("--source")
				add(stableDexJar.get().asFile.absolutePath)
				add("--source")
				add(volatileDexJar.get().asFile.absolutePath)
				appJars.files.forEach {
					add("--target")
					add(it.absolutePath)
				}
			}.joinToString("\n"),
		)
		val output = ByteArrayOutputStream()
		val exec =
			execOperations.javaexec {
				classpath(d8)
				mainClass.set("com.android.tools.r8.tracereferences.TraceReferences")
				maxHeapSize = "4g"
				args("@${argFile.absolutePath}")
				standardOutput = output
				errorOutput = output
				isIgnoreExitValue = true
			}
		val text = output.toString(Charsets.UTF_8)
		// A crash, a rejected argument or a changed message format leaves no line to parse: that is not a pass.
		if (exec.exitValue != 0 && text.lineSequence().none { KotlinPayloadTrace.owner(it) != null }) {
			throw GradleException("TraceReferences failed (exit ${exec.exitValue}) without a missing reference:\n$text")
		}

		val apks = apkFiles.asFileTree.filter { it.extension == "apk" }.files
		val apkFile = apks.singleOrNull() ?: throw GradleException("Expected one APK in ${apkFiles.files}, found ${apks.size}")
		val result =
			KotlinPayloadTrace.read(text, KotlinPayloadTrace.apkClassNames(apkFile), KotlinPayloadTrace.classNames(appJars.files))
		val blockers = result.blockers
		val report =
			buildString {
				append("Traced against ${appJars.files.size} class jars and ${apkFile.name}.\n")
				append("Blockers (${blockers.size}): references into ${KotlinPayloadTrace.OWN_PACKAGES} that nothing resolves.\n")
				blockers.forEach { append("  ").append(it).append('\n') }
				append("Classes no input defines (${result.missingClasses.size}):\n")
				result.missingClasses.forEach { append("  ").append(it).append('\n') }
				append("Members missing from the app's classes (${result.missingMembers.size}):\n")
				result.missingMembers.forEach { append("  ").append(it).append('\n') }
			}
		val reportOut = reportFile.get().asFile
		reportOut.writeText(report)
		logger.lifecycle(
			"${result.missingClasses.size} missing classes, ${result.missingMembers.size} missing members, " +
				"${blockers.size} blockers: $reportOut",
		)
		if (blockers.isNotEmpty()) {
			val list = blockers.joinToString("\n")
			throw GradleException("The Kotlin payload names ${blockers.size} classes or members the app lacks:\n$list")
		}
	}
}
