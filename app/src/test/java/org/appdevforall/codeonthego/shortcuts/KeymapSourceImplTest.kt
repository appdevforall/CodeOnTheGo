package org.appdevforall.codeonthego.shortcuts

import android.app.Application
import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.commands.Command
import org.appdevforall.codeonthego.commands.CommandArgumentSchema
import org.appdevforall.codeonthego.commands.CommandArguments
import org.appdevforall.codeonthego.commands.CommandContext
import org.appdevforall.codeonthego.commands.CommandParameter
import org.appdevforall.codeonthego.commands.CommandParameterType
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapParameter
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KeymapSourceImplTest {
	@get:Rule
	val folder = TemporaryFolder()

	private class FakeCommand(
		override val id: String,
		override val argumentSchema: CommandArgumentSchema = CommandArgumentSchema.NONE,
	) : Command {
		override val title = "Title of $id"

		override fun isEnabled(
			context: CommandContext,
			arguments: CommandArguments,
		) = true

		override fun run(
			context: CommandContext,
			arguments: CommandArguments,
		) = Unit
	}

	private val tabCommand =
		FakeCommand(
			"ide.command.bottomPanel.show",
			CommandArgumentSchema(
				listOf(CommandParameter("tab", CommandParameterType.OneOf(setOf("ideLogs", "buildOutput")), isRequired = true)),
			),
		)
	private val commands = listOf<Command>(tabCommand)

	private val ctrlOnly = KeyModifiers(ctrl = true, shift = false, alt = false, meta = false)
	private val ctrlS = Keystroke(KeyEvent.KEYCODE_S, ctrlOnly)
	private val ctrlE = Keystroke(KeyEvent.KEYCODE_E, ctrlOnly)

	private val defaults =
		KeymapLayer(
			"defaults",
			listOf(
				KeymapEntry.Add(
					Keybinding(KeySequence(listOf(ctrlS)), "ide.editor.files.saveAll", emptyMap(), setOf(ShortcutContext.EDITOR), false),
				),
			),
		)

	private lateinit var userFile: File
	private lateinit var store: KeymapStore
	private lateinit var source: KeymapSourceImpl

	@Before
	fun setUp() {
		userFile = File(folder.root, "keybindings.json")
		store = KeymapStore({ userFile }, defaults, KeymapFileParser { id -> commands.firstOrNull { it.id == id } })
		source = KeymapSourceImpl(store, { commands }, { listOf("ide.editor.files.saveAll" to "Save all") })
	}

	private fun targetsOn(stroke: Keystroke) =
		store.keymap.candidates(stroke, setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.EDITOR), false).map { it.target }

	@Test
	fun formatWritesWhatTheParserReads() {
		val strokes =
			listOf(
				Keystroke(KeyEvent.KEYCODE_E, KeyModifiers(ctrl = true, shift = true, alt = true, meta = true)),
				Keystroke(KeyEvent.KEYCODE_F4, KeyModifiers.NONE),
				Keystroke(KeyEvent.KEYCODE_COMMA, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false)),
				Keystroke(KeyEvent.KEYCODE_DPAD_UP, KeyModifiers(ctrl = false, shift = false, alt = true, meta = false)),
			)

		for (stroke in strokes) {
			assertThat(KeystrokeNotation.parseSequence(KeystrokeNotation.format(stroke)).strokes.single()).isEqualTo(stroke)
		}
		assertThat(KeystrokeNotation.format(strokes[0])).isEqualTo("ctrl+shift+alt+meta+e")
	}

	@Test
	fun defaultBindingsUseFileNotation() {
		assertThat(source.defaultBindings())
			.containsExactly(KeymapBinding("ctrl+s", "ide.editor.files.saveAll", emptyMap(), setOf(KeymapContext.EDITOR), false))
	}

	@Test
	fun bindableTargetsListCommandsWithParametersAndActions() {
		assertThat(source.bindableTargets())
			.containsExactly(
				KeymapTarget(
					"ide.command.bottomPanel.show",
					"Title of ide.command.bottomPanel.show",
					KeymapTarget.Kind.COMMAND,
					listOf(KeymapParameter("tab", KeymapParameter.Type.ONE_OF, listOf("buildOutput", "ideLogs"), true)),
				),
				KeymapTarget("ide.editor.files.saveAll", "Save all", KeymapTarget.Kind.ACTION, emptyList()),
			).inOrder()
	}

	@Test
	fun absentUserFileReadsAsEmpty() {
		val keymap = source.userKeymap()

		assertThat(keymap.entries).isEmpty()
		assertThat(keymap.problems).isEmpty()
	}

	@Test
	fun writtenEntriesApplyAtOnceAndReadBack() {
		val entries =
			listOf(
				KeymapUserEntry.Add(
					KeymapBinding("ctrl+e", "ide.command.bottomPanel.show", mapOf("tab" to "ideLogs"), setOf(KeymapContext.EDITOR), true),
				),
				KeymapUserEntry.Remove("ctrl+s", "ide.editor.files.saveAll", setOf(KeymapContext.EDITOR)),
			)

		val result = source.writeUserEntries(entries)

		assertThat(result.saved).isTrue()
		assertThat(result.problems).isEmpty()
		assertThat(targetsOn(ctrlE)).containsExactly("ide.command.bottomPanel.show")
		assertThat(targetsOn(ctrlS)).isEmpty()
		assertThat(source.userKeymap().entries).isEqualTo(entries)
	}

	@Test
	fun invalidEntryIsReportedAndNothingIsWritten() {
		userFile.writeText(ORIGINAL)

		val result =
			source.writeUserEntries(
				listOf(
					KeymapUserEntry.Add(KeymapBinding("ctrl+e", "ide.editor.files.saveAll")),
					KeymapUserEntry.Add(KeymapBinding("ctrl+e", "ide.command.bottomPanel.show")),
				),
			)

		assertThat(result.saved).isFalse()
		assertThat(result.problems.map { it.entryIndex }).containsExactly(1)
		assertThat(userFile.readText()).isEqualTo(ORIGINAL)
	}

	@Test
	fun unknownKeyNameIsReportedAndNothingIsWritten() {
		val result = source.writeUserEntries(listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+nosuchkey", "x"))))

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().message).contains("nosuchkey")
		assertThat(userFile.exists()).isFalse()
	}

	@Test
	fun argumentJsonCannotCarryIsRejected() {
		val result =
			source.writeUserEntries(
				listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "x", mapOf("list" to listOf(1, 2))))),
			)

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
		assertThat(result.problems.single().message).contains("list")
		assertThat(userFile.exists()).isFalse()
	}

	@Test
	fun nullArgumentReachesValidation() {
		val arguments = mapOf("tab" to "ideLogs", "unexpected" to null)
		val result =
			source.writeUserEntries(listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "ide.command.bottomPanel.show", arguments))))

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().message).contains("unexpected")
		assertThat(userFile.exists()).isFalse()
	}

	@Test
	fun nonFiniteNumberIsRejected() {
		val result =
			source.writeUserEntries(listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "future.action", mapOf("n" to Double.NaN)))))

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
		assertThat(result.problems.single().message).contains("\"n\"")
		assertThat(userFile.exists()).isFalse()
	}

	@Test
	fun addNamingARemovalIsRejected() {
		val result = source.writeUserEntries(listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+s", "-ide.editor.files.saveAll"))))

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
		assertThat(targetsOn(ctrlS)).containsExactly("ide.editor.files.saveAll")
		assertThat(userFile.exists()).isFalse()
	}

	@Test
	fun failedReloadIsNotReportedAsSaved() {
		// The write sees the real file; the reload after it sees a directory, which cannot be read.
		var calls = 0
		val parser = KeymapFileParser { id -> commands.firstOrNull { it.id == id } }
		val failingStore = KeymapStore({ if (calls++ == 0) userFile else folder.root }, defaults, parser)
		val failingSource = KeymapSourceImpl(failingStore, { commands }, { emptyList() })

		val result = failingSource.writeUserEntries(listOf(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "x"))))

		assertThat(result.saved).isFalse()
		assertThat(result.problems.single().message).contains("cannot read")
	}

	@Test
	fun userKeymapReportsTheFileProblems() {
		userFile.writeText("""{"version":1,"bindings":[{"key":"ctrl+e","command":"x"},{"key":"ctrl+","command":"y"}]}""")

		val keymap = source.userKeymap()

		assertThat(keymap.entries).containsExactly(KeymapUserEntry.Add(KeymapBinding("ctrl+e", "x")))
		assertThat(keymap.problems.map { it.entryIndex }).containsExactly(1)
	}

	private companion object {
		const val ORIGINAL = """{"version": 1, "bindings": []}"""
	}
}
