package com.itsaky.androidide.shortcuts.groups

import android.view.KeyEvent
import com.itsaky.androidide.actions.main.CloneRepositoryAction
import com.itsaky.androidide.actions.main.CreateProjectAction
import com.itsaky.androidide.actions.main.OpenProjectAction
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.ShortcutContext

internal class ProjectsAndSolutionsGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrl(KeyEvent.KEYCODE_N), CreateProjectAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrl(KeyEvent.KEYCODE_O), OpenProjectAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_O), CloneRepositoryAction.ID, ShortcutContext.MAIN),
		)
}
