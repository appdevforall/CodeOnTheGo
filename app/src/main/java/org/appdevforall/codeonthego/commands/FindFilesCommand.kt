package org.appdevforall.codeonthego.commands

import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction

/**
 * Opens the sidebar on the file tree and opens its file search. Unlike the sidebar command it never
 * closes anything, so pressing it again just refocuses the search.
 *
 * @property title Human-readable name.
 */
class FindFilesCommand(
	override val title: String,
) : Command {
	override val id: String
		get() = ID

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean = context.capability<SidebarNavigator>() != null && context.capability<FileSearchController>() != null

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		val navigator = context.capability<SidebarNavigator>() ?: return
		val search = context.capability<FileSearchController>() ?: return
		navigator.open(FileTreeSidebarAction.ID)
		search.openSearch()
	}

	/** Command ID. */
	companion object {
		/** ID that key bindings refer to. */
		const val ID = "ide.command.fileTree.findFiles"
	}
}
