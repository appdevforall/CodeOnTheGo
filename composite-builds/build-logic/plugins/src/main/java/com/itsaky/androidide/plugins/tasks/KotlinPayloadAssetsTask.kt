package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Writes the debug APK's Kotlin payload assets (ADR 0020) under [ASSET_DIR]: the volatile part, its key, and
 * the key of the stable part the APK expects to find in `assets-<arch>.zip`.
 */
@CacheableTask
abstract class KotlinPayloadAssetsTask : DefaultTask() {
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val volatileJar: RegularFileProperty

	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val stableKeyFile: RegularFileProperty

	/** Only orders this task after the check; its content is not used. */
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val verifyReport: RegularFileProperty

	@get:OutputDirectory
	abstract val outputDirectory: DirectoryProperty

	@TaskAction
	fun write() {
		val dir = File(outputDirectory.get().asFile.apply { deleteRecursively() }, ASSET_DIR).apply { mkdirs() }
		val volatile = volatileJar.get().asFile
		volatile.copyTo(File(dir, "volatile.jar"))
		File(dir, "volatile.key").writeText(KotlinPayloadArchive.fileKey(volatile))
		File(dir, "stable.key").writeText(
			stableKeyFile
				.get()
				.asFile
				.readText()
				.trim(),
		)
	}

	private companion object {
		// Must match KotlinPayloadSource.ASSET_DIR in :app's debug source set.
		const val ASSET_DIR = "data/common/kotlin-payload"
	}
}
