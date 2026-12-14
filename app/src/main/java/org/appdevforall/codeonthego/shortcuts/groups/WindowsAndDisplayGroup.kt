package org.appdevforall.codeonthego.shortcuts.groups

import android.view.KeyEvent
import org.appdevforall.codeonthego.actions.main.OpenTerminalAction
import org.appdevforall.codeonthego.actions.main.PreferencesAction
import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.PreferencesSidebarAction
import org.appdevforall.codeonthego.actions.sidebar.TerminalSidebarAction
import org.appdevforall.codeonthego.commands.DismissCommand
import org.appdevforall.codeonthego.commands.OpenKeymapFileCommand
import org.appdevforall.codeonthego.commands.ShowBottomPanelCommand
import org.appdevforall.codeonthego.commands.ShowSidebarCommand
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.shortcuts.Keybinding
import org.appdevforall.codeonthego.shortcuts.ShortcutContext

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
