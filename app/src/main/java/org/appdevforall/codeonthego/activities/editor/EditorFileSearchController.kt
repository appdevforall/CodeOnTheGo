package org.appdevforall.codeonthego.activities.editor

import org.appdevforall.codeonthego.commands.FileSearchController
import org.appdevforall.codeonthego.fragments.sidebar.FileTreeFragment
import org.appdevforall.codeonthego.viewmodel.EditorViewModel

/**
 * [FileSearchController] for the editor's file tree.
 *
 * @param viewModel Carries search requests to the file tree, which may not have a view yet.
 * @param fileTree Returns the file tree fragment, or null when it has not been created.
 * @param focusSidebar Moves focus into the sidebar.
 */
internal class EditorFileSearchController(
	private val viewModel: EditorViewModel,
	private val fileTree: () -> FileTreeFragment?,
	private val focusSidebar: () -> Unit,
) : FileSearchController {
	override val isSearchOpen: Boolean
		get() = fileTree()?.isSearchOpen == true

	override fun openSearch() {
		viewModel.requestFileSearch()
	}

	override fun closeSearch() {
		fileTree()?.closeSearch()
		// The search box hides, and Android would otherwise move its focus to the editor under the drawer.
		focusSidebar()
	}
}
