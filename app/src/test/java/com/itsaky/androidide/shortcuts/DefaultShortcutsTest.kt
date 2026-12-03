package com.itsaky.androidide.shortcuts

import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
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
import com.itsaky.androidide.actions.sidebar.PreferencesSidebarAction
import com.itsaky.androidide.actions.sidebar.TerminalSidebarAction
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Requirement: the built-in shortcuts bind the same keys to the same actions, per screen, as they
 * did before shortcuts moved onto the keymap.
 */
@RunWith(RobolectricTestRunner::class)
class DefaultShortcutsTest {
	private data class DefaultShortcut(
		val context: ShortcutContext,
		val stroke: Keystroke,
		val actionId: String,
	)

	private fun ctrl(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

	private fun ctrlShift(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))

	private fun ctrlAlt(keyCode: Int) = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = true, meta = false))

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

	@Test
	fun defaultShortcutsBindTheSameKeysToTheSameActions() {
		val actual =
			DefaultKeymap
				.layer()
				.entries
				.filterIsInstance<KeymapEntry.Add>()
				.flatMap { entry ->
					val binding = entry.binding
					binding.contexts.map { shortcutContext ->
						DefaultShortcut(shortcutContext, binding.sequence.strokes.single(), binding.target)
					}
				}.toSet()

		assertThat(actual).containsExactlyElementsIn(expected)
	}
}
