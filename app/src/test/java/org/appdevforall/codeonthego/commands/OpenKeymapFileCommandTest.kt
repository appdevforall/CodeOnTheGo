package org.appdevforall.codeonthego.commands

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.shortcuts.KeymapFileParser
import org.appdevforall.codeonthego.viewmodel.MainDispatcherRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Requirement: opening the keymap file creates it with an empty, valid keymap when it is missing,
 * never overwrites an existing one, and opens it in the editor.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OpenKeymapFileCommandTest {
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	private class RecordingEditorFileOpener : EditorFileOpener {
		val opened = mutableListOf<File>()

		override fun open(file: File) {
			opened += file
		}
	}

	private val job = SupervisorJob()
	private val opener = RecordingEditorFileOpener()

	private fun keymapFile(): File = File(temporaryFolder.root, "home/keybindings.json")

	private fun commandFor(file: File?): OpenKeymapFileCommand =
		OpenKeymapFileCommand(title = "Open keymap file", keymapFile = { file }, scope = CoroutineScope(job))

	private fun contextWith(capabilities: List<Any>): CommandContext =
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), capabilities)

	private suspend fun runToCompletion(command: OpenKeymapFileCommand) {
		command.run(contextWith(listOf(opener)), CommandArguments.EMPTY)
		job.children.toList().joinAll()
	}

	@Test
	fun openKeymapFileCreatesMissingFileWithEmptyBindings() =
		runTest {
			val file = keymapFile()

			runToCompletion(commandFor(file))

			val result = KeymapFileParser { null }.parse(file.readText(), "user")
			assertThat(result.problems).isEmpty()
			assertThat(result.layer.entries).isEmpty()
		}

	@Test
	fun openKeymapFileKeepsExistingContent() =
		runTest {
			val file = keymapFile()
			file.parentFile!!.mkdirs()
			val existing = """{"version": 1, "bindings": [{"key": "ctrl+k", "command": "x"}]}"""
			file.writeText(existing)

			runToCompletion(commandFor(file))

			assertThat(file.readText()).isEqualTo(existing)
		}

	@Test
	fun openKeymapFileOpensIt() =
		runTest {
			val file = keymapFile()

			runToCompletion(commandFor(file))

			assertThat(opener.opened).containsExactly(file)
		}

	@Test
	fun openKeymapFileDisabledWithoutOpener() {
		assertThat(commandFor(keymapFile()).isEnabled(contextWith(emptyList()), CommandArguments.EMPTY)).isFalse()
	}

	@Test
	fun openKeymapFileDisabledUntilFileLocationKnown() {
		assertThat(commandFor(null).isEnabled(contextWith(listOf(opener)), CommandArguments.EMPTY)).isFalse()
	}

	@Test
	fun openKeymapFileEnabledWithOpenerAndFile() {
		assertThat(commandFor(keymapFile()).isEnabled(contextWith(listOf(opener)), CommandArguments.EMPTY)).isTrue()
	}
}
