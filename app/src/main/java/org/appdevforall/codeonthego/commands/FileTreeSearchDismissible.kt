package org.appdevforall.codeonthego.commands

import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction

/**
 * Lets Esc close the file tree search while the sidebar shows the file tree.
 *
 * Closes only the search; the sidebar stays open for the next Esc to close.
 *
 * @param sidebar Tells whether the sidebar is showing the file tree.
 * @param fileSearch The file tree's search.
 */
internal class FileTreeSearchDismissible(
	private val sidebar: SidebarNavigator,
	private val fileSearch: FileSearchController,
) : Dismissible {
	override val isShowing: Boolean
		get() = sidebar.isOpenOn(FileTreeSidebarAction.ID) && fileSearch.isSearchOpen

	override fun dismiss() {
		fileSearch.closeSearch()
	}
}
