package org.appdevforall.codeonthego.commands

import java.io.File

/** Opens and closes the editor's sidebar drawer on one of its destinations. */
interface SidebarNavigator {
	/** Returns whether the sidebar can show [destination], the route of a sidebar action. */
	fun hasDestination(destination: String): Boolean

	/** Returns whether the sidebar is open and showing [destination]. */
	fun isOpenOn(destination: String): Boolean

	/** Opens the sidebar and shows [destination]. */
	fun open(destination: String)

	/** Closes the sidebar. */
	fun close()
}

/** Expands and collapses the editor's bottom panel on one of its tabs. */
interface BottomPanelController {
	/** Returns whether the panel is fully expanded with [tab] selected. */
	fun isExpandedOn(tab: Int): Boolean

	/** Expands the panel and selects [tab]. */
	fun expand(tab: Int)

	/** Collapses the panel. */
	fun collapse()
}

/** Opens the file tree's file search. */
interface FileSearchController {
	/** Whether the file tree's search is open. */
	val isSearchOpen: Boolean

	/** Opens the search and focuses its input, whether or not the file tree has been shown yet. */
	fun openSearch()

	/** Closes the search and moves focus to the sidebar, which stays open. */
	fun closeSearch()
}

/** Something on screen that Esc can close, such as a popup or a panel. */
interface Dismissible {
	/** Whether it is showing now. */
	val isShowing: Boolean

	/** Closes it. */
	fun dismiss()
}

/** Opens a file in the editor. */
fun interface EditorFileOpener {
	/** Opens [file] in an editor tab. */
	fun open(file: File)
}
