package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.CompileClasspath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

/**
 * Dexes one part of the Kotlin payload with build-tools' D8 and writes it as a jar a `DexClassLoader` reads:
 * the dex STORED, the inputs' Java resources beside it, zip-aligned. Used for both parts; see ADR 0020.
 */
@CacheableTask
abstract class DexKotlinPayloadTask : DefaultTask() {
	@get:Classpath
	abstract val programJars: ConfigurableFileCollection

	@get:Classpath
	abstract val resourceJars: ConfigurableFileCollection

	/** Resolves references only; D8 dexes none of it. Empty for the stable part, keeping app jars out of it. */
	@get:CompileClasspath
	abstract val classpathJars: ConfigurableFileCollection

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val libraryJar: RegularFileProperty

	/** See [KotlinPayloadKeyTask.d8Jar]. */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val d8Jar: ConfigurableFileCollection

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val desugarConfigJar: RegularFileProperty

	/** A file collection for the reason [KotlinPayloadKeyTask.d8Jar] is one. */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val zipalign: ConfigurableFileCollection

	/** The same list [KotlinPayloadKeyTask.d8Args] gets, so the key names what was dexed. */
	@get:Input
	abstract val d8Args: ListProperty<String>

	@get:OutputFile
	abstract val outputJar: RegularFileProperty

	@get:Inject
	abstract val execOperations: ExecOperations

	@get:Inject
	abstract val fileSystemOperations: FileSystemOperations

	@TaskAction
	fun dex() {
		val d8 = KotlinPayloadKeyTask.requireD8(d8Jar)
		val zipalignTool = KotlinPayloadKeyTask.requireBuildTool(zipalign)
		val work = temporaryDir
		fileSystemOperations.delete { delete(work.listFiles().orEmpty()) }
		val dexDir = File(work, "dex").apply { mkdirs() }
		val desugarJson =
			File(work, "desugar.json").apply {
				writeBytes(KotlinPayloadArchive.readEntry(desugarConfigJar.get().asFile, KotlinPayloadArchive.DESUGAR_JSON))
			}

		// An argument file: the volatile part's classpath is the app's whole runtime classpath.
		val argFile = File(work, "d8.args")
		argFile.writeText(
			buildList {
				addAll(d8Args.get())
				add("--lib")
				add(libraryJar.get().asFile.absolutePath)
				classpathJars.files.forEach {
					add("--classpath")
					add(it.absolutePath)
				}
				add("--desugared-lib")
				add(desugarJson.absolutePath)
				add("--output")
				add(dexDir.absolutePath)
				programJars.files.forEach { add(it.absolutePath) }
			}.joinToString("\n"),
		)

		// D8 writes tens of thousands of Info notes on the compiler jar (Kotlin metadata newer than it reads,
		// types it does not see without a classpath); they go to a file, and only errors to the build log.
		val log = File(work, "d8.log")
		val started = System.nanoTime()
		val result =
			log.outputStream().use { stream ->
				execOperations.javaexec {
					classpath(d8)
					mainClass.set("com.android.tools.r8.D8")
					maxHeapSize = "8g"
					args("@${argFile.absolutePath}")
					standardOutput = stream
					errorOutput = stream
					isIgnoreExitValue = true
				}
			}
		if (result.exitValue != 0) {
			val errors = log.readLines().filter { it.startsWith("Error") }.take(20)
			throw GradleException("D8 failed (exit ${result.exitValue}); full output in $log\n" + errors.joinToString("\n"))
		}
		logger.lifecycle("D8 dexed the Kotlin payload part in ${(System.nanoTime() - started) / 1_000_000_000} s (output in $log)")

		val unaligned = File(work, "unaligned.jar")
		KotlinPayloadArchive.writeArchive(dexDir, (programJars.files + resourceJars.files).toList(), unaligned)
		val out = outputJar.get().asFile
		out.parentFile.mkdirs()
		execOperations.exec {
			commandLine(zipalignTool.absolutePath, "-f", "4", unaligned.absolutePath, out.absolutePath)
		}
	}
}
