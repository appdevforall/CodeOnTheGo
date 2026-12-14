package org.appdevforall.codeonthego.commands

import org.appdevforall.codeonthego.adapters.EditorBottomSheetTabAdapter

/**
 * Toggles the editor bottom panel on a tab: expands it there, or collapses it when it is already
 * expanded on that tab.
 *
 * @property title Human-readable name.
 */
class ShowBottomPanelCommand(
	override val title: String,
) : Command {
	override val id: String
		get() = ID

	override val argumentSchema: CommandArgumentSchema
		get() = SCHEMA

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean = context.capability<BottomPanelController>() != null

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		val tab = arguments.text(PARAM_TAB)?.let(TABS::get) ?: return
		val controller = context.capability<BottomPanelController>() ?: return
		if (controller.isExpandedOn(tab)) {
			controller.collapse()
		} else {
			controller.expand(tab)
		}
	}

	/** Command ID and argument names. */
	companion object {
		/** ID that key bindings refer to. */
		const val ID = "ide.command.bottomPanel.show"

		/** Argument naming the tab to show, such as `buildOutput`. */
		const val PARAM_TAB = "tab"

		// Names are the keymap file's vocabulary; the constants are tab positions and may move.
		private val TABS =
			mapOf(
				"buildOutput" to EditorBottomSheetTabAdapter.TAB_BUILD_OUTPUT,
				"appLogs" to EditorBottomSheetTabAdapter.TAB_APPLICATION_LOGS,
				"ideLogs" to EditorBottomSheetTabAdapter.TAB_IDE_LOGS,
				"diagnostics" to EditorBottomSheetTabAdapter.TAB_DIAGNOSTICS,
				"searchResults" to EditorBottomSheetTabAdapter.TAB_SEARCH_RESULTS,
				"debugger" to EditorBottomSheetTabAdapter.TAB_DEBUGGER,
				"git" to EditorBottomSheetTabAdapter.TAB_GIT,
				"profiler" to EditorBottomSheetTabAdapter.TAB_PROFILER,
			)

		private val SCHEMA =
			CommandArgumentSchema(
				listOf(CommandParameter(PARAM_TAB, CommandParameterType.OneOf(TABS.keys), isRequired = true)),
			)
	}
}
