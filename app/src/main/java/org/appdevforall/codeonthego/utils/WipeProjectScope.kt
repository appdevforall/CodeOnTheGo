package org.appdevforall.codeonthego.utils

import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.app.AppWipeService
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import java.io.File

/**
 * Where projects may live while Instant Wipe is on: only where a wipe deletes them, in the projects folder
 * and in the app's own folders, the terminal's home among them, which it empties. A project opened,
 * created or cloned anywhere else would outlive the wipe.
 */
internal object WipeProjectScope {
	/**
	 * The app's own folders, those the wipe empties. If they can't be told, no project counts as in one. The
	 * terminal and [Environment] name the data folder /data/data/<package>, Android /data/user/0/<package>:
	 * one folder, but not always a link, so neither path's canonical form need be the other's.
	 * A test replaces it.
	 */
	internal var ownFolders: () -> List<File> = {
		runCatching { AppWipeService.ownFolders(BaseApplication.baseInstance) + listOfNotNull(File(Environment.DEFAULT_ROOT).parentFile) }
			.getOrDefault(emptyList())
	}

	/** Whether [dir] may be opened, created or cloned into now. */
	fun allows(
		dir: File,
		wipeArmed: Boolean = SecurityPreferences.instantWipeEnabled,
		root: File = projectsRoot(),
	): Boolean = !wipeArmed || isCovered(dir, root)

	/**
	 * Whether a project named [name] may be created in [saveLocation] now. Its folder is the location
	 * plus the name, and a name such as "../x" leads out of the location.
	 */
	fun allowsNew(
		saveLocation: File,
		name: String?,
		wipeArmed: Boolean = SecurityPreferences.instantWipeEnabled,
		root: File = projectsRoot(),
	): Boolean = allows(if (name == null) saveLocation else File(saveLocation, name), wipeArmed, root)

	/** Whether a wipe deletes [dir]. */
	fun isCovered(
		dir: File,
		root: File = projectsRoot(),
	): Boolean = isInside(dir, root) || ownFolders().any { isInside(dir, it) }

	private fun isInside(
		dir: File,
		root: File,
	): Boolean {
		val base = canonical(root)
		val target = canonical(dir)
		return target == base || target.startsWith(base + File.separator)
	}

	/**
	 * The folders among [locations] (Recents rows) that exist and that a wipe would leave, each once. A folder that
	 * holds [root], such as the storage root, is left out: deleting it would take far more than projects.
	 */
	fun outside(
		locations: List<String>,
		root: File = projectsRoot(),
	): List<File> =
		locations
			.map(::File)
			.filter { it.isDirectory && !isCovered(it, root) && !isInside(root, it) }
			.distinctBy(::canonical)

	private fun canonical(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}
