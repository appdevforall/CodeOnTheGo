package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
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
 * Writes the key that names one part of the Kotlin payload (see [KotlinPayloadArchive.key]). It never runs
 * D8 to dex anything, so a debug build learns the stable part's name without paying for its dex.
 */
@CacheableTask
abstract class KotlinPayloadKeyTask : DefaultTask() {
	@get:Classpath
	abstract val programJars: ConfigurableFileCollection

	@get:Classpath
	abstract val resourceJars: ConfigurableFileCollection

	/**
	 * Build-tools' `d8.jar`: its version is part of the key. A file collection, not a file property, so a
	 * missing build-tools reaches the action and its message instead of Gradle's input validation.
	 */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val d8Jar: ConfigurableFileCollection

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val desugarConfigJar: RegularFileProperty

	/** The API level of the `android.jar` D8 reads through `--lib`. */
	@get:Input
	abstract val compileSdk: Property<Int>

	@get:Input
	abstract val d8Args: ListProperty<String>

	@get:OutputFile
	abstract val keyFile: RegularFileProperty

	@get:Inject
	abstract val execOperations: ExecOperations

	@TaskAction
	fun write() {
		val d8 = requireD8(d8Jar)
		val key =
			KotlinPayloadArchive.key(
				programJars.files.toList(),
				resourceJars.files.toList(),
				d8Version(execOperations, d8),
				KotlinPayloadArchive.readEntry(desugarConfigJar.get().asFile, KotlinPayloadArchive.DESUGAR_JSON),
				compileSdk.get(),
				d8Args.get(),
			)
		keyFile.get().asFile.writeText(key)
	}

	internal companion object {
		fun requireD8(d8Jar: FileCollection): File = requireBuildTool(d8Jar)

		/** The one file of [tool], a file of build-tools 36.0.0, or the sdkmanager command that installs it. */
		fun requireBuildTool(tool: FileCollection): File {
			val file = tool.singleFile
			if (!file.isFile) {
				throw GradleException("build-tools 36.0.0 is missing: run sdkmanager \"build-tools;36.0.0\" ($file not found)")
			}
			return file
		}

		/** The first line of `D8 --version`, e.g. "D8 8.10.9-dev (build ...)". */
		fun d8Version(
			exec: ExecOperations,
			d8: File,
		): String {
			val out = ByteArrayOutputStream()
			exec.javaexec {
				classpath(d8)
				mainClass.set("com.android.tools.r8.D8")
				args("--version")
				standardOutput = out
			}
			return out
				.toString(Charsets.UTF_8)
				.lineSequence()
				.first { it.isNotBlank() }
				.trim()
		}
	}
}
