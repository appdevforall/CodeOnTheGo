package org.appdevforall.codeonthego.shortcuts.groups

import android.view.KeyEvent
import org.appdevforall.codeonthego.actions.file.CloseFileAction
import org.appdevforall.codeonthego.actions.file.SaveFileAction
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.shortcuts.Keybinding
import org.appdevforall.codeonthego.shortcuts.ShortcutContext

internal class FileManagementGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrl(KeyEvent.KEYCODE_S), SaveFileAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_F4), CloseFileAction.ID, ShortcutContext.EDITOR),
		)
}
