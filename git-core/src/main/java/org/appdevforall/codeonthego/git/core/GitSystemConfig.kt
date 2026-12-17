package org.appdevforall.codeonthego.git.core

import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import java.io.File

/**
 * Edits the system git config that the bundled native git reads.
 */
object GitSystemConfig {
	/**
	 * Adds a `safe.directory` entry to [configFile] that lets git work in every repository under
	 * [directory], whoever owns it, unless the entry is already there. Every other entry is kept.
	 *
	 * The entry is the directory's path followed by a slash and an asterisk, a form git reads from 2.46 on.
	 */
	fun trustRepositoriesUnder(
		configFile: File,
		directory: File,
	) {
		val entry = directory.absolutePath + "/*"
		val config = FileBasedConfig(configFile, FS.DETECTED)
		config.load()
		val directories = config.getStringList("safe", null, "directory").toList()
		if (entry in directories) {
			return
		}
		config.setStringList("safe", null, "directory", directories + entry)
		config.save()
	}
}
