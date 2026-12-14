package org.appdevforall.codeonthego.shortcuts.groups

import android.view.KeyEvent
import org.appdevforall.codeonthego.actions.main.CloneRepositoryAction
import org.appdevforall.codeonthego.actions.main.CreateProjectAction
import org.appdevforall.codeonthego.actions.main.OpenProjectAction
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.shortcuts.Keybinding
import org.appdevforall.codeonthego.shortcuts.ShortcutContext

internal class ProjectsAndSolutionsGroup : ShortcutGroup {
	override fun shortcuts(): List<Keybinding> =
		listOf(
			defaultBinding(ctrl(KeyEvent.KEYCODE_N), CreateProjectAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrl(KeyEvent.KEYCODE_O), OpenProjectAction.ID, ShortcutContext.MAIN),
			defaultBinding(ctrlShift(KeyEvent.KEYCODE_O), CloneRepositoryAction.ID, ShortcutContext.MAIN),
		)
}
