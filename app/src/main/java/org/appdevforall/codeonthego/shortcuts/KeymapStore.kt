package org.appdevforall.codeonthego.shortcuts

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
 * @property defaults The built-in bindings, the lowest layer.
 * @property parser Reads the contents of [userFile] into the top layer.
 */
class KeymapStore(
	private val userFileProvider: () -> File?,
	val defaults: KeymapLayer,
	val parser: KeymapFileParser,
) {
	/** The keymap to dispatch with. Starts as the defaults alone until [reloadIfChanged] runs. */
	@Volatile
	var keymap: Keymap = Keymap.compose(listOf(defaults))
		private set

	/** The user keymap file, or null until the IDE home directory is known. */
	fun userFile(): File? = userFileProvider()

	// Null until the first load, and again after a failed read so the next reload retries.
	private var loaded: UserKeymapContent? = null

	/**
	 * Re-reads [userFile] and rebuilds the keymap when its content differs from the last load; the
	 * first call always loads. Content, not modified time, decides: an edit can keep both the time
	 * and the length. Does disk I/O on the calling thread, so keep it off the main thread.
	 *
	 * @return The report of the reload, or null when the content is unchanged or the file's location
	 * is not known yet.
	 */
	@Synchronized
	fun reloadIfChanged(): KeymapLoadReport? {
		val userFile = userFileProvider() ?: return null
		val current =
			try {
				if (userFile.exists()) UserKeymapContent.Present(userFile.readText()) else UserKeymapContent.Absent
			} catch (e: IOException) {
				loaded = null
				keymap = Keymap.compose(listOf(defaults))
				return KeymapLoadReport(listOf(KeymapProblem(null, "cannot read ${userFile.name}: ${e.message}")))
			}
		if (current == loaded) return null
		loaded = current

		return when (current) {
			UserKeymapContent.Absent -> {
				keymap = Keymap.compose(listOf(defaults))
				KeymapLoadReport(emptyList())
			}

			is UserKeymapContent.Present -> {
				val result = parser.parse(current.text, "user")
				keymap = Keymap.compose(listOf(defaults, result.layer))
				KeymapLoadReport(result.problems)
			}
		}
	}

	/**
	 * Replaces the user keymap file with [text] and reloads it, so the change applies at once. The
	 * write goes to a temporary file that is then moved over the old one, so a failed write never
	 * leaves a half-written keymap. Does disk I/O on the calling thread.
	 *
	 * @return The report of the reload, or null when the file's location is not known yet.
	 * @throws IOException if the file cannot be written
	 */
	@Synchronized
	@Throws(IOException::class)
	fun replaceUserFile(text: String): KeymapLoadReport? {
		val userFile = userFileProvider() ?: return null
		// The temporary file must share the keymap's directory, or the move cannot be atomic.
		val directory = userFile.absoluteFile.parentFile ?: throw IOException("${userFile.name} has no parent directory")
		directory.mkdirs()
		val temporary = File.createTempFile(userFile.name, ".tmp", directory)
		try {
			temporary.writeText(text)
			Files.move(
				temporary.toPath(),
				userFile.toPath(),
				StandardCopyOption.REPLACE_EXISTING,
				StandardCopyOption.ATOMIC_MOVE,
			)
		} finally {
			temporary.delete()
		}
		// Null means the text equals what is loaded already, so the keymap in effect matches it.
		return reloadIfChanged() ?: KeymapLoadReport(emptyList())
	}
}

/** What the user keymap file held when it was read. */
private sealed interface UserKeymapContent {
	/** The file did not exist. */
	data object Absent : UserKeymapContent

	/** The file existed with [text]. */
	data class Present(
		val text: String,
	) : UserKeymapContent
}
