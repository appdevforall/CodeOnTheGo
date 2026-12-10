package com.itsaky.androidide.shortcuts.groups

import android.view.KeyEvent
import com.itsaky.androidide.actions.etc.FindInFileAction
import com.itsaky.androidide.actions.etc.FindInProjectAction
import com.itsaky.androidide.actions.etc.ReplaceInProjectAction
import com.itsaky.androidide.commands.FindFilesCommand
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.ShortcutContext

internal class SearchAndReplaceGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_F), FindInProjectAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_F), FindInFileAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_R), ReplaceInProjectAction.ID, ShortcutContext.EDITOR),
			editorCommandBinding(ctrlShift(KeyEvent.KEYCODE_N), FindFilesCommand.ID, emptyMap()),
		)
}
