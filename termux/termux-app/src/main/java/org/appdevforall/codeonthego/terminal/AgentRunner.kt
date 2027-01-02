package org.appdevforall.codeonthego.terminal

import com.termux.shared.termux.TermuxConstants
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Runs plugin commands through the `agent-run.sh` script, which the session's bash executes. A
 * command is handed over in a file rather than on the command line, so it needs no quoting and the
 * line the session shows stays short.
 *
 * @param directory where the runner and the command files are written; its absolute path is what
 *   the session's shell runs, so a profile that changes `$TMPDIR` does not lose the runner.
 */
class AgentRunner(
	private val directory: File,
) {
	private val scriptPath get() = "${directory.path}/$SCRIPT_NAME"

	/**
	 * Writes the runner, [command] and its [workingDirectory] where the runner reads them. Does file
	 * I/O, so call it off the main thread.
	 *
	 * @return the id the command runs under.
	 */
	fun prepare(
		command: String,
		workingDirectory: String?,
	): String {
		// Short, because a reused session shows it on the line that runs the command.
		val id = UUID.randomUUID().toString().take(ID_LENGTH)
		directory.mkdirs()
		installScript()
		File(directory, "$id.cmd").writeText(command)
		File(directory, "$id.show").writeText(displayed(command))
		File(directory, "$id.dir").writeText(workingDirectory.orEmpty())
		return id
	}

	// Written only when missing or stale, and then as a new file renamed over the old one: bash reads
	// a script as it goes, so rewriting it in place would cut short a run in another session.
	private fun installScript() {
		val file = File(directory, SCRIPT_NAME)
		if (file.isFile && file.readText() == script) return
		val temp = File.createTempFile(SCRIPT_NAME, null, directory)
		try {
			temp.writeText(script)
			if (!temp.renameTo(file)) throw IOException("Could not install $file")
		} finally {
			temp.delete()
		}
	}

	/**
	 * Takes back command [id] unless its runner already took it, so it never runs. Does file I/O, so
	 * call it off the main thread.
	 *
	 * @return true if taken back; false if the runner took it first, or it was never prepared.
	 */
	fun withdraw(id: String): Boolean = File(directory, "$id.cmd").delete().also { if (it) discard(id) }

	/**
	 * Deletes every file of command [id], which has ended or will never run. The runner deletes them
	 * once it reads them, but not when its session dies before it starts. Does file I/O, so call it
	 * off the main thread.
	 */
	fun discard(id: String) {
		// As the runner does: only an id like ours, so the prefix cannot reach other files.
		if (!ID.matches(id)) return
		directory
			.listFiles()
			.orEmpty()
			.filter { it.isFile && it.name.startsWith("$id.") }
			.forEach(File::delete)
	}

	/**
	 * The bash arguments of a new session: run command [id], then become an interactive login shell
	 * for the commands typed after it. Both are login shells, so every command starts with the
	 * profile sourced. The INT trap keeps the first shell alive when Ctrl-C stops the command.
	 */
	fun firstRunArguments(id: String): Array<String> =
		arrayOf("-l", "-c", "trap : INT; bash \"$scriptPath\" \"\$1\"; exec bash -l", "cogo", id)

	/** What is typed into an idle session to run command [id]: clear the prompt line, then run it. */
	fun typedRunLine(id: String): String = "${ControlKeys.CTRL_U}bash \"$scriptPath\" $id\r"

	companion object {
		private const val SCRIPT_NAME = "agent-run"
		private const val ID_LENGTH = 8

		/** What the runner and [discard] accept as an id: [prepare]'s are 8 hex digits. */
		private val ID = Regex("[A-Za-z0-9_-]+")

		/** The option on each of the runner's shell-integration marks naming the command. */
		const val ID_OPTION = "cogo-id"

		/** The option on each of the runner's shell-integration marks giving the runner's process id. */
		const val PID_OPTION = "cogo-pid"

		private val script: String by lazy {
			checkNotNull(AgentRunner::class.java.getResource("agent-run.sh")) { "agent-run.sh is missing" }.readText()
		}

		/**
		 * Runs commands from Termux's tmp directory. Termux clears it when its service stops, but not
		 * after a force-stop or a crash, so the runner and [discard] delete each command's files.
		 */
		val termux = AgentRunner(File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH))

		/**
		 * [command] as the session shows it before running it: each control character but tab and
		 * newline written as `<U+001B>`. Printed raw, a value in a plugin's command line would drive
		 * the terminal: OSC 52 sets the clipboard, and a CR or a cursor move rewrites the echo.
		 */
		internal fun displayed(command: String): String =
			buildString {
				for (c in command) {
					val control = c < ' ' || c in '\u007f'..'\u009f' // C0, DEL and C1
					if (control && c != '\t' && c != '\n') {
						append("<U+")
							.append(
								c.code
									.toString(16)
									.uppercase()
									.padStart(4, '0'),
							).append('>')
					} else {
						append(c)
					}
				}
			}
	}
}

/** Control characters written to a session as if typed. */
internal object ControlKeys {
	/** Interrupts the foreground command. */
	const val CTRL_C = "\u0003"

	/** Clears what is typed at the prompt. */
	const val CTRL_U = "\u0015"
}
