package org.appdevforall.codeonthego.utils

import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import java.io.File

/**
 * Where projects may live while Instant Wipe is on: only in the projects folder, the one place a wipe
 * deletes them. A project opened, created or cloned anywhere else would outlive the wipe.
 */
internal object WipeProjectScope {
	/** Whether [dir] may be opened, created or cloned into now. */
	fun allows(
		dir: File,
		wipeArmed: Boolean = SecurityPreferences.instantWipeEnabled,
		root: File = projectsRoot(),
	): Boolean = !wipeArmed || isInside(dir, root)

	fun isInside(
		dir: File,
		root: File,
	): Boolean {
		val base = canonical(root)
		val target = canonical(dir)
		return target == base || target.startsWith(base + File.separator)
	}

	/**
	 * The folders among [locations] (Recents rows) that exist outside [root], each once. A folder that
	 * holds [root], such as the storage root, is left out: deleting it would take far more than projects.
	 */
	fun outside(
		locations: List<String>,
		root: File = projectsRoot(),
	): List<File> =
		locations
			.map(::File)
			.filter { it.isDirectory && !isInside(it, root) && !isInside(root, it) }
			.distinctBy(::canonical)

	private fun canonical(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}
