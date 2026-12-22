package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/**
 * Checks the Kotlin payload without its stable dex, so a debug build never pays for that D8 run: no class in
 * two places a parent-first loader would confuse, the files the compiler and the LSP need, no dependency held
 * back to an older version than a build linking `:lsp:kotlin` would get, and, where
 * build-tools' D8 has TraceReferences, no reference from the volatile part that nothing resolves.
 */
@CacheableTask
abstract class VerifyKotlinPayloadTask : DefaultTask() {
	@get:Classpath
	abstract val stableJars: ConfigurableFileCollection

	@get:Classpath
	abstract val volatileJars: ConfigurableFileCollection

	/**
	 * The volatile part as dexed, the source TraceReferences traces. Its class files would not do: D8
	 * rewrites the indy string concatenation and lambdas that `android.jar` cannot resolve, and drops
	 * annotations that live only in class files.
	 */
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val volatileDexJar: RegularFileProperty

	/** The debug app's runtime classes. */
	@get:Classpath
	abstract val appJars: ConfigurableFileCollection

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val libraryJar: RegularFileProperty

	/** See [KotlinPayloadKeyTask.d8Jar]. */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val d8Jar: ConfigurableFileCollection

	/** `group:module` to version, as a build that links `:lsp:kotlin` resolves them. See [KotlinPayloadArchive.downgrades]. */
	@get:Input
	abstract val linkedVersions: MapProperty<String, String>

	/** `group:module` to version, as the debug app resolves them. */
	@get:Input
	abstract val appVersions: MapProperty<String, String>

	@get:OutputFile
	abstract val reportFile: RegularFileProperty

	@get:Inject
	abstract val execOperations: ExecOperations

	@TaskAction
	fun verify() {
		val report = StringBuilder()
		val problems =
			KotlinPayloadArchive.problems(stableJars.files.toList(), volatileJars.files.toList(), appJars.files.toList()) +
				KotlinPayloadArchive.downgrades(linkedVersions.get(), appVersions.get())
		problems.forEach { report.append(it).append('\n') }

		val d8 = KotlinPayloadKeyTask.requireD8(d8Jar)
		var traceFailed = false
		if (KotlinPayloadArchive.hasEntry(d8, KotlinPayloadArchive.TRACE_REFERENCES)) {
			traceReferences(d8)?.let {
				traceFailed = true
				report.append("TraceReferences found references from the volatile part that nothing resolves:\n").append(it)
			}
		} else {
			val note = "TraceReferences is not in $d8: the volatile part's references were not traced."
			logger.warn(note)
			report.append(note).append('\n')
		}

		reportFile.get().asFile.writeText(report.toString())
		if (problems.isNotEmpty() || traceFailed) {
			throw GradleException("The Kotlin payload's inputs are inconsistent:\n$report")
		}
	}

	/** Null when every reference resolves, else D8's missing references (its Info notes left out). */
	private fun traceReferences(d8: File): String? {
		val argFile = File(temporaryDir, "trace.args")
		argFile.writeText(
			buildList {
				add("--check")
				add("--lib")
				add(libraryJar.get().asFile.absolutePath)
				add("--source")
				add(volatileDexJar.get().asFile.absolutePath)
				(appJars.files + stableJars.files).forEach {
					add("--target")
					add(it.absolutePath)
				}
			}.joinToString("\n"),
		)
		val output = ByteArrayOutputStream()
		val started = System.nanoTime()
		val result =
			execOperations.javaexec {
				classpath(d8)
				mainClass.set("com.android.tools.r8.tracereferences.TraceReferences")
				maxHeapSize = "4g"
				args("@${argFile.absolutePath}")
				standardOutput = output
				errorOutput = output
				isIgnoreExitValue = true
			}
		logger.info("TraceReferences took ${(System.nanoTime() - started) / 1_000_000} ms")
		if (result.exitValue == 0) return null
		val text = output.toString(Charsets.UTF_8)
		val missing =
			text
				.lineSequence()
				.filter { it.startsWith("Error") || it.startsWith("Missing") }
				.distinct()
				.toList()
		if (missing.isEmpty()) return text
		// The desugared library's j$ classes are in the app's dex, not its class jars; the
		// traceKotlinPayloadReferences task checks them against the APK.
		// By the owner only: a member of an app class whose signature names a j$ type is the app's to hold.
		val (desugared, other) = missing.partition { KotlinPayloadTrace.owner(it)?.startsWith("j$.") == true }
		if (desugared.isNotEmpty()) logger.lifecycle("TraceReferences: ${desugared.size} j$ references left to the APK trace")
		return other.ifEmpty { null }?.joinToString("\n", postfix = "\n")
	}
}
