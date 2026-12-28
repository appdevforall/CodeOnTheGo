package com.itsaky.androidide.plugins.tasks

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.encoder.BrotliOutputStream
import com.aayushatharva.brotli4j.encoder.Encoder
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Puts the prebuilt library files (ADFA-7441) into the app's assets under [ASSET_DIR]: each `<name>.db` the
 * generator wrote, Brotli-compressed to the `<name>.db.br` its manifest names, and the manifest itself.
 * When [jarList] is empty (a build without the downloaded assets), the generator is skipped and the assets
 * get nothing, so the app scans every library, even if [inputDirectory] still holds an earlier build's files.
 */
abstract class CompressPrebuiltJvmSymbolsTask : DefaultTask() {
	@get:InputFiles
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val inputDirectory: DirectoryProperty

	/** The collected JARs' list; the generator ran only if it is not empty. */
	@get:InputFile
	@get:PathSensitive(PathSensitivity.NONE)
	abstract val jarList: RegularFileProperty

	@get:OutputDirectory
	abstract val outputDirectory: DirectoryProperty

	@TaskAction
	fun compress() {
		val out = File(outputDirectory.get().asFile.apply { deleteRecursively() }, ASSET_DIR)
		val input = inputDirectory.get().asFile
		val manifest = File(input, MANIFEST)
		if (jarList
				.get()
				.asFile
				.readText()
				.isBlank() || !manifest.isFile
		) {
			logger.warn("Prebuilt JVM symbols: no JARs collected; the app ships none.")
			return
		}
		out.mkdirs()
		Brotli4jLoader.ensureAvailability()
		val params = Encoder.Parameters().setQuality(11).setWindow(24)
		val lines = manifest.readLines()
		for (line in lines.drop(2).filter { it.isNotBlank() }) {
			val compressed = line.split('\t')[1]
			val db = File(input, compressed.removeSuffix(".br"))
			BrotliOutputStream(File(out, compressed).outputStream(), params).use { stream ->
				db.inputStream().use { it.copyTo(stream) }
			}
		}
		manifest.copyTo(File(out, MANIFEST))
		logger.lifecycle("Prebuilt JVM symbols: ${lines.size - 2} libraries, ${out.walk().sumOf { it.length() } / 1024} KiB")
	}

	private companion object {
		// Must match PrebuiltLibraries.ASSET_DIR and MANIFEST in :lsp:jvm-symbol-index.
		const val ASSET_DIR = "prebuilt-jvm-symbols"
		const val MANIFEST = "manifest.txt"
	}
}
