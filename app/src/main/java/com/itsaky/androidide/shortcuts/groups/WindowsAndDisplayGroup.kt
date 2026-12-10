package com.itsaky.androidide.shortcuts.groups

import android.view.KeyEvent
import com.itsaky.androidide.actions.main.OpenTerminalAction
import com.itsaky.androidide.actions.main.PreferencesAction
import com.itsaky.androidide.actions.sidebar.FileTreeSidebarAction
import com.itsaky.androidide.actions.sidebar.PreferencesSidebarAction
import com.itsaky.androidide.actions.sidebar.TerminalSidebarAction
import com.itsaky.androidide.commands.DismissCommand
import com.itsaky.androidide.commands.OpenKeymapFileCommand
import com.itsaky.androidide.commands.ShowBottomPanelCommand
import com.itsaky.androidide.commands.ShowSidebarCommand
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.ShortcutContext

internal class WindowsAndDisplayGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(alt(KeyEvent.KEYCODE_F12), TerminalSidebarAction.ID, ShortcutContext.EDITOR),
			defaultBinding(alt(KeyEvent.KEYCODE_F12), OpenTerminalAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrlAlt(KeyEvent.KEYCODE_S), PreferencesSidebarAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrlAlt(KeyEvent.KEYCODE_S), PreferencesAction.ID, ShortcutContext.MAIN),
			editorCommandBinding(
				alt(KeyEvent.KEYCODE_1),
				ShowSidebarCommand.ID,
				mapOf(ShowSidebarCommand.PARAM_DESTINATION to FileTreeSidebarAction.ID),
			),
			editorCommandBinding(
				// Android Studio binds no key to its Build window; Alt+4 is its Run window, where build output shows.
				alt(KeyEvent.KEYCODE_4),
				ShowBottomPanelCommand.ID,
				mapOf(ShowBottomPanelCommand.PARAM_TAB to "buildOutput"),
			),
			editorCommandBinding(unmodified(KeyEvent.KEYCODE_ESCAPE), DismissCommand.ID, emptyMap()),
			editorCommandBinding(ctrlShift(KeyEvent.KEYCODE_COMMA), OpenKeymapFileCommand.ID, emptyMap()),
		)
}
