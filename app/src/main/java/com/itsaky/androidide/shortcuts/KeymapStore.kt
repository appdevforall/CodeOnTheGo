package com.itsaky.androidide.shortcuts

import java.io.File
import java.io.IOException

/**
 * What a reload of the user keymap file found.
 *
 * @property problems Everything rejected in the file; empty when it loaded cleanly or is absent.
 */
data class KeymapLoadReport(
	val problems: List<KeymapProblem>,
)

/**
 * Holds the keymap in effect: the defaults, plus the user's keymap file when there is one.
 *
 * @param userFileProvider Supplies the user keymap file, or null while the IDE home directory is not
 * known yet. The file itself may not exist.
 * @param defaults The built-in bindings, the lowest layer.
 * @param parser Reads the contents of [userFile] into the top layer.
 */
class KeymapStore(
	private val userFileProvider: () -> File?,
	private val defaults: KeymapLayer,
	private val parser: KeymapFileParser,
) {
	/** The keymap to dispatch with. Starts as the defaults alone until [reloadIfChanged] runs. */
	@Volatile
	var keymap: Keymap = Keymap.compose(listOf(defaults))
		private set

	/** The user keymap file, or null until the IDE home directory is known. */
	fun userFile(): File? = userFileProvider()

	private var loadedModified: Long? = null
	private var loadedLength: Long? = null

	/**
	 * Re-reads [userFile] when its modified time or length differs from the last load; the first
	 * call always loads. Does disk I/O on the calling thread, so keep it off the main thread.
	 *
	 * @return The report of the reload, or null when the file is unchanged or its location is not known yet.
	 */
	@Synchronized
	fun reloadIfChanged(): KeymapLoadReport? {
		val userFile = userFileProvider() ?: return null
		val modified = if (userFile.exists()) userFile.lastModified() else 0L
		val length = if (userFile.exists()) userFile.length() else 0L
		if (modified == loadedModified && length == loadedLength) return null
		loadedModified = modified
		loadedLength = length

		if (!userFile.exists()) {
			keymap = Keymap.compose(listOf(defaults))
			return KeymapLoadReport(emptyList())
		}
		val text =
			try {
				userFile.readText()
			} catch (e: IOException) {
				keymap = Keymap.compose(listOf(defaults))
				return KeymapLoadReport(listOf(KeymapProblem(null, "cannot read ${userFile.name}: ${e.message}")))
			}
		val result = parser.parse(text, "user")
		keymap = Keymap.compose(listOf(defaults, result.layer))
		return KeymapLoadReport(result.problems)
	}
}
