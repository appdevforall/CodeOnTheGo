package org.appdevforall.codeonthego.plugins.build

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Copies the plugin project's `README.md`, if it has one, into the `.cgp`'s assets so Code on the Go can show it offline. */
abstract class BundlePluginReadme : DefaultTask() {
	/** The plugin project's readme; it may not exist. */
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val readme: ConfigurableFileCollection

	/** Generated assets directory the readme is copied into. */
	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	init {
		group = "build"
		description = "Packages the plugin's $SOURCE_NAME so Code on the Go can show it offline"
	}

	@TaskAction
	fun bundle() {
		val target = outputDir.get().asFile.resolve(ASSET_NAME)
		target.delete()
		val source = readme.files.singleOrNull { it.isFile } ?: return
		target.parentFile.mkdirs()
		source.copyTo(target)
	}

	companion object {
		/** The readme's name in the plugin project directory. */
		const val SOURCE_NAME = "README.md"

		/** The readme's name in the `.cgp`'s assets; Code on the Go reads `assets/cgp-readme.md`. */
		const val ASSET_NAME = "cgp-readme.md"
	}
}
