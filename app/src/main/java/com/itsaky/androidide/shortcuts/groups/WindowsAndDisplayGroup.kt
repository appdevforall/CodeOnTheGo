package com.itsaky.androidide.shortcuts.groups

import android.view.KeyEvent
import com.itsaky.androidide.actions.main.OpenTerminalAction
import com.itsaky.androidide.actions.main.PreferencesAction
import com.itsaky.androidide.actions.sidebar.PreferencesSidebarAction
import com.itsaky.androidide.actions.sidebar.TerminalSidebarAction
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.ShortcutContext

internal class WindowsAndDisplayGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrlAlt(KeyEvent.KEYCODE_T), TerminalSidebarAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrlAlt(KeyEvent.KEYCODE_T), OpenTerminalAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrl(KeyEvent.KEYCODE_COMMA), PreferencesSidebarAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_COMMA), PreferencesAction.ID, ShortcutContext.MAIN),
		)
}
