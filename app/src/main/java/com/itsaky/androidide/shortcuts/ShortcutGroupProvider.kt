package com.itsaky.androidide.shortcuts

import com.itsaky.androidide.shortcuts.groups.FileManagementGroup
import com.itsaky.androidide.shortcuts.groups.ProjectsAndSolutionsGroup
import com.itsaky.androidide.shortcuts.groups.SearchAndReplaceGroup
import com.itsaky.androidide.shortcuts.groups.ShortcutGroup
import com.itsaky.androidide.shortcuts.groups.WindowsAndDisplayGroup

/**
 * Provides the set of available shortcut groups for the IDE.
 */
class ShortcutGroupProvider {
	/** Returns every built-in group, in the order their bindings enter the default keymap. */
	fun all(): List<ShortcutGroup> =
		listOf(
			ProjectsAndSolutionsGroup(),
			WindowsAndDisplayGroup(),
			FileManagementGroup(),
			SearchAndReplaceGroup(),
		)
}
