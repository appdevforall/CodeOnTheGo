package com.itsaky.androidide.commands

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException

/**
 * Opens the user keymap file in the editor, first creating it with no bindings if it is missing.
 *
 * @property title Human-readable name.
 * @param keymapFile Supplies the keymap file, or null while its location is not known yet.
 * @param scope Runs the file creation; it must outlive the screen that triggered the command.
 */
class OpenKeymapFileCommand(
	override val title: String,
	private val keymapFile: () -> File?,
	private val scope: CoroutineScope,
) : Command {
	override val id: String
		get() = ID

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean = keymapFile() != null && context.capability<EditorFileOpener>() != null

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		val file = keymapFile() ?: return
		val opener = context.capability<EditorFileOpener>() ?: return
		scope.launch {
			val exists = withContext(Dispatchers.IO) { createIfMissing(file) }
			if (exists) {
				withContext(Dispatchers.Main) { opener.open(file) }
			}
		}
	}

	private fun createIfMissing(file: File): Boolean =
		try {
			file.parentFile?.mkdirs()
			if (!file.exists()) {
				file.writeText(EMPTY_KEYMAP)
			}
			true
		} catch (e: IOException) {
			log.error("Cannot create keymap file {}", file, e)
			false
		}

	/** Command ID. */
	companion object {
		/** ID that key bindings refer to. */
		const val ID = "ide.command.keymap.openFile"

		private const val EMPTY_KEYMAP = """{"version": 1, "bindings": []}"""

		private val log = LoggerFactory.getLogger(OpenKeymapFileCommand::class.java)
	}
}
