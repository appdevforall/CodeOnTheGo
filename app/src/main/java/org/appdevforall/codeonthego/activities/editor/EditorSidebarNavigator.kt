package org.appdevforall.codeonthego.activities.editor

import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.SidebarActionItem
import org.appdevforall.codeonthego.commands.SidebarNavigator
import org.appdevforall.codeonthego.viewmodel.EditorViewModel

/**
 * [SidebarNavigator] for the editor's start drawer.
 *
 * @param viewModel Holds the drawer state and the sidebar's destination.
 * @param isDrawerOpen Reads the drawer itself, because opening it by swipe or the hamburger does
 * not update [EditorViewModel.startDrawerOpened].
 */
internal class EditorSidebarNavigator(
	private val viewModel: EditorViewModel,
	private val isDrawerOpen: () -> Boolean,
) : SidebarNavigator {
	// Rail items without a fragment run an action instead of showing a destination.
	override fun hasDestination(destination: String): Boolean =
		(ActionsRegistry.getInstance().findAction(ActionItem.Location.EDITOR_SIDEBAR, destination) as? SidebarActionItem)
			?.fragmentClass != null

	override fun isOpenOn(destination: String): Boolean = isDrawerOpen() && viewModel.sidebarDestination == destination

	override fun open(destination: String) {
		viewModel.startDrawerOpened = true
		viewModel.requestSidebarDestination(destination)
	}

	override fun close() {
		viewModel.startDrawerOpened = false
	}
}
