package org.appdevforall.codeonthego.shortcuts.groups

import android.view.KeyEvent
import org.appdevforall.codeonthego.actions.etc.FindInFileAction
import org.appdevforall.codeonthego.actions.etc.FindInProjectAction
import org.appdevforall.codeonthego.actions.etc.ReplaceInProjectAction
import org.appdevforall.codeonthego.commands.FindFilesCommand
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.shortcuts.Keybinding
import org.appdevforall.codeonthego.shortcuts.ShortcutContext

internal class SearchAndReplaceGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_F), FindInProjectAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_F), FindInFileAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_R), ReplaceInProjectAction.ID, ShortcutContext.EDITOR),
			editorCommandBinding(ctrlShift(KeyEvent.KEYCODE_N), FindFilesCommand.ID, emptyMap()),
		)
}
