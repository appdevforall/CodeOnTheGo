package com.itsaky.androidide.git.core

import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import java.io.File

/**
 * Edits the system git config that the bundled native git reads.
 */
object GitSystemConfig {
	/**
	 * Adds `safe.directory = *` to [configFile] unless it is already there, keeping every other entry.
	 */
	fun trustAllRepositories(configFile: File) {
		val config = FileBasedConfig(configFile, FS.DETECTED)
		config.load()
		val directories = config.getStringList("safe", null, "directory").toList()
		if ("*" in directories) {
			return
		}
		config.setStringList("safe", null, "directory", directories + "*")
		config.save()
	}
}
