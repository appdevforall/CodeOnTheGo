package com.itsaky.androidide.shortcuts.groups

import android.view.KeyEvent
import com.itsaky.androidide.actions.file.CloseFileAction
import com.itsaky.androidide.actions.file.SaveFileAction
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.ShortcutContext

internal class FileManagementGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrl(KeyEvent.KEYCODE_S), SaveFileAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_W), CloseFileAction.ID, ShortcutContext.EDITOR),
			defaultBinding(ctrl(KeyEvent.KEYCODE_F4), CloseFileAction.ID, ShortcutContext.EDITOR),
		)
}
