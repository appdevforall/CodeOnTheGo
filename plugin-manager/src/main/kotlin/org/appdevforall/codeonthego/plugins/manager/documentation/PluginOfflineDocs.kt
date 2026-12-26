package org.appdevforall.codeonthego.plugins.manager.documentation

import org.appdevforall.codeonthego.plugins.manager.core.deleteWithoutFollowingLinks
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Which offline docs a plugin's `.cgp` carries: the readme the plugin builder packages, and HTML documentation. */
data class PluginOfflineDocs(
	val hasReadme: Boolean,
	val hasDocumentation: Boolean,
) {
	companion object {
		private const val README_ENTRY = "assets/cgp-readme.md"
		private const val DOCS_ENTRY_PREFIX = "assets/docs/"
		private const val DOCS_DIR = "docs"

		/** The readme's path under a directory [extract] wrote. */
		const val README_FILE = "README.md"

		/** The documentation's entry page under a directory [extract] wrote. */
		const val DOCUMENTATION_INDEX_FILE = "$DOCS_DIR/index.html"

		/** Reads which offline docs [cgp] carries. */
		fun read(cgp: File): PluginOfflineDocs =
			ZipFile(cgp).use { zip ->
				PluginOfflineDocs(
					hasReadme = zip.getEntry(README_ENTRY) != null,
					hasDocumentation = zip.getEntry(DOCS_ENTRY_PREFIX + "index.html") != null,
				)
			}

		/** Replaces the contents of [targetDir] with [cgp]'s readme and documentation, at [README_FILE] and under `docs/`. */
		fun extract(
			cgp: File,
			targetDir: File,
		) {
			if (!targetDir.deleteWithoutFollowingLinks()) throw IOException("Could not clear $targetDir")
			val root = targetDir.toPath().toAbsolutePath().normalize()
			ZipFile(cgp).use { zip ->
				for (entry in zip.entries()) {
					if (entry.isDirectory) continue
					val relativePath =
						when {
							entry.name == README_ENTRY -> README_FILE
							entry.name.startsWith(DOCS_ENTRY_PREFIX) -> "$DOCS_DIR/" + entry.name.removePrefix(DOCS_ENTRY_PREFIX)
							else -> continue
						}
					val target = root.resolve(relativePath).normalize()
					if (!target.startsWith(root)) throw IOException("${entry.name} would extract outside $targetDir")
					val file = target.toFile()
					file.parentFile.mkdirs()
					zip.getInputStream(entry).use { input -> file.outputStream().use(input::copyTo) }
				}
			}
		}
	}
}
