package com.itsaky.androidide.shortcuts

import android.app.Application
import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.itsaky.androidide.actions.etc.FindInFileAction
import com.itsaky.androidide.actions.etc.FindInProjectAction
import com.itsaky.androidide.actions.etc.ReplaceInProjectAction
import com.itsaky.androidide.actions.file.CloseFileAction
import com.itsaky.androidide.actions.file.SaveFileAction
import com.itsaky.androidide.actions.main.CloneRepositoryAction
import com.itsaky.androidide.actions.main.CreateProjectAction
import com.itsaky.androidide.actions.main.OpenProjectAction
import com.itsaky.androidide.actions.main.OpenTerminalAction
import com.itsaky.androidide.actions.main.PreferencesAction
import com.itsaky.androidide.actions.sidebar.FileTreeSidebarAction
import com.itsaky.androidide.actions.sidebar.PreferencesSidebarAction
import com.itsaky.androidide.actions.sidebar.TerminalSidebarAction
import com.itsaky.androidide.commands.DismissCommand
import com.itsaky.androidide.commands.FindFilesCommand
import com.itsaky.androidide.commands.OpenKeymapFileCommand
import com.itsaky.androidide.commands.ShowBottomPanelCommand
import com.itsaky.androidide.commands.ShowSidebarCommand
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: the built-in shortcuts bind the same keys to the same actions, per screen, as they
 * did before shortcuts moved onto the keymap, plus the sidebar, bottom-panel, find-files, dismiss
 * and open-keymap-file commands and nothing else.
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
			editor(ctrlAlt(KeyEvent.KEYCODE_T), TerminalSidebarAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_COMMA), PreferencesSidebarAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_S), SaveFileAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_W), CloseFileAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_F4), CloseFileAction.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_F), FindInProjectAction.ID),
			editor(ctrl(KeyEvent.KEYCODE_F), FindInFileAction.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_R), ReplaceInProjectAction.ID),
			main(ctrlAlt(KeyEvent.KEYCODE_T), OpenTerminalAction.ID),
			main(ctrl(KeyEvent.KEYCODE_COMMA), PreferencesAction.ID),
			main(ctrl(KeyEvent.KEYCODE_N), CreateProjectAction.ID),
			main(ctrl(KeyEvent.KEYCODE_O), OpenProjectAction.ID),
			main(ctrlShift(KeyEvent.KEYCODE_O), CloneRepositoryAction.ID),
		)

	private val expectedCommandDefaults =
		setOf(
			editor(ctrlShift(KeyEvent.KEYCODE_E), ShowSidebarCommand.ID),
			editor(ctrlShift(KeyEvent.KEYCODE_U), ShowBottomPanelCommand.ID),
			editor(ctrl(KeyEvent.KEYCODE_P), FindFilesCommand.ID),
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

	/** Requirement: Ctrl+Shift+E shows the file tree sidebar, even while a text field has focus. */
	@Test
	fun ctrlShiftEShowsFileTreeSidebarFromTextInput() {
		val binding = defaultBindingOf(ShowSidebarCommand.ID)

		assertThat(binding.rawArguments).containsExactly(ShowSidebarCommand.PARAM_DESTINATION, FileTreeSidebarAction.ID)
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Ctrl+Shift+U shows the build output panel, even while a text field has focus. */
	@Test
	fun ctrlShiftUShowsBuildOutputFromTextInput() {
		val binding = defaultBindingOf(ShowBottomPanelCommand.ID)

		assertThat(binding.rawArguments).containsExactly(ShowBottomPanelCommand.PARAM_TAB, "buildOutput")
		assertThat(binding.firesInTextInput).isTrue()
	}

	/** Requirement: Ctrl+P finds files with no arguments, even while a text field has focus. */
	@Test
	fun ctrlPFindsFilesFromTextInput() {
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
