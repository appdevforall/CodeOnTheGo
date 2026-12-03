package com.itsaky.androidide.commands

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
