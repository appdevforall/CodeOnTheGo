package org.appdevforall.codeonthego.shortcuts

import android.app.Application
import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.actions.etc.FindInFileAction
import org.appdevforall.codeonthego.actions.etc.FindInProjectAction
import org.appdevforall.codeonthego.actions.etc.ReplaceInProjectAction
import org.appdevforall.codeonthego.actions.file.CloseFileAction
import org.appdevforall.codeonthego.actions.file.SaveFileAction
import org.appdevforall.codeonthego.actions.main.CloneRepositoryAction
import org.appdevforall.codeonthego.actions.main.CreateProjectAction
import org.appdevforall.codeonthego.actions.main.OpenProjectAction
import org.appdevforall.codeonthego.actions.main.OpenTerminalAction
import org.appdevforall.codeonthego.actions.main.PreferencesAction
import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.PreferencesSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.TerminalSidebarAction
import org.appdevforall.codeonthego.commands.DismissCommand
import org.appdevforall.codeonthego.commands.FindFilesCommand
import org.appdevforall.codeonthego.commands.OpenKeymapFileCommand
import org.appdevforall.codeonthego.commands.ShowBottomPanelCommand
import org.appdevforall.codeonthego.commands.ShowSidebarCommand
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: the built-in shortcuts follow Android Studio's default Windows/Linux keymap, per
 * screen, for every action Android Studio also has; the rest (project list actions, open keymap
 * file) use keys Android Studio leaves unbound. Nothing else is bound.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DefaultShortcutsTest {
	private data class DefaultShortcut(
		val context: ShortcutContext,
		val stroke: Keystroke,
		val actionId: String,
	)

	private fun ctrl(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

	private fun ctrlShift(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))

	private fun alt(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = false, shift = false, alt = true, meta = false))

	private fun ctrlAlt(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = true, meta = false))

	private fun plain(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = false, shift = false, alt = false, meta = false))

	private fun editor(
		stroke: Keystroke,
		actionId: String,
	) = DefaultShortcut(ShortcutContext.EDITOR, stroke, actionId)

	private fun main(
		stroke: Keystroke,
		actionId: String,
	) = DefaultShortcut(ShortcutContext.MAIN, stroke, actionId)

	private val expected =
		setOf(
			editor(alt(KeyEvent.KEYCODE_F12), TerminalSidebarAction.ID),
			editor(ctrlAlt(KeyEvent.KEYCODE_S), PreferencesSidebarAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_S), SaveFileAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_F4), CloseFileAction.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_F), FindInProjectAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_F), FindInFileAction.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_R), ReplaceInProjectAction.ID),
			main(alt(KeyEvent.KEYCODE_F12), OpenTerminalAction.ID),
			main(ctrlAlt(KeyEvent.KEYCODE_S), PreferencesAction.ID),
			main(ctrl(KeyEvent.KEYCODE_N), CreateProjectAction.ID),
			main(ctrl(KeyEvent.KEYCODE_O), OpenProjectAction.ID),
			main(ctrlShift(KeyEvent.KEYCODE_O), CloneRepositoryAction.ID),
		)

	private val expectedCommandDefaults =
		setOf(
			editor(alt(KeyEvent.KEYCODE_1), ShowSidebarCommand.ID),
			editor(alt(KeyEvent.KEYCODE_4), ShowBottomPanelCommand.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_N), FindFilesCommand.ID),
			editor(plain(KeyEvent.KEYCODE_ESCAPE), DismissCommand.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_COMMA), OpenKeymapFileCommand.ID),
		)

	private fun defaultBindings(): List<Keybinding> =
		DefaultKeymap
			.layer()
			.entries
			.filterIsInstance<KeymapEntry.Add>()
			.map { it.binding }

	private fun defaultBindingOf(target: String): Keybinding = defaultBindings().single { it.target == target }

	@Test
	fun defaultShortcutsBindTheSameKeysToTheSameActions() {
		val actual =
			defaultBindings()
				.flatMap { binding ->
					binding.contexts.map { shortcutContext ->
						DefaultShortcut(shortcutContext, binding.sequence.strokes.single(), binding.target)
					}
				}.toSet()

		assertThat(actual).containsExactlyElementsIn(expected + expectedCommandDefaults)
	}

	/** Requirement: the original shortcuts take no arguments and never fire while a text field has focus. */
	@Test
	fun originalShortcutsIgnoreTextInputAndTakeNoArguments() {
		val originals =
			defaultBindings().filter { binding ->
				binding.contexts.any { DefaultShortcut(it, binding.sequence.strokes.single(), binding.target) in expected }
			}

		assertThat(originals.flatMap { it.contexts }).hasSize(expected.size)
		originals.forEach { binding ->
			assertWithMessage(binding.target).that(binding.firesInTextInput).isFalse()
			assertWithMessage(binding.target).that(binding.rawArguments).isEmpty()
		}
	}

	/** Requirement: Alt+1 shows the file tree sidebar, even while a text field has focus. */
	@Test
	fun altOneShowsFileTreeSidebarFromTextInput() {
		val binding = defaultBindingOf(ShowSidebarCommand.ID)

		assertThat(binding.rawArguments).containsExactly(ShowSidebarCommand.PARAM_DESTINATION, FileTreeSidebarAction.ID)
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Alt+4 shows the build output panel, even while a text field has focus. */
	@Test
	fun altFourShowsBuildOutputFromTextInput() {
		val binding = defaultBindingOf(ShowBottomPanelCommand.ID)

		assertThat(binding.rawArguments).containsExactly(ShowBottomPanelCommand.PARAM_TAB, "buildOutput")
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Ctrl+Shift+N finds files with no arguments, even while a text field has focus. */
	@Test
	fun ctrlShiftNFindsFilesFromTextInput() {
		val binding = defaultBindingOf(FindFilesCommand.ID)

		assertThat(binding.rawArguments).isEmpty()
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Esc dismisses with no arguments, even while a text field has focus. */
	@Test
	fun escapeDismissesFromTextInput() {
		val binding = defaultBindingOf(DismissCommand.ID)

		assertThat(binding.rawArguments).isEmpty()
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Ctrl+Shift+Comma opens the keymap file with no arguments, even while a text field has focus. */
	@Test
	fun ctrlShiftCommaOpensKeymapFileFromTextInput() {
		val binding = defaultBindingOf(OpenKeymapFileCommand.ID)

		assertThat(binding.rawArguments).isEmpty()
		assertThat(binding.firesInTextInput).isTrue()
	}
}
