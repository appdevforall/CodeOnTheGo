package com.itsaky.androidide.activities.editor

import com.itsaky.androidide.commands.FileSearchController
import com.itsaky.androidide.fragments.sidebar.FileTreeFragment
import com.itsaky.androidide.viewmodel.EditorViewModel

/**
 * [FileSearchController] for the editor's file tree.
 *
 * @param viewModel Carries search requests to the file tree, which may not have a view yet.
 * @param fileTree Returns the file tree fragment, or null when it has not been created.
 */
internal class EditorFileSearchController(
	private val viewModel: EditorViewModel,
	private val fileTree: () -> FileTreeFragment?,
) : FileSearchController {
	override val isSearchOpen: Boolean
		get() = fileTree()?.isSearchOpen == true

	override fun openSearch() {
		viewModel.requestFileSearch()
	}
}
