package org.appdevforall.codeonthego.commands

/**
 * Toggles the editor sidebar on a destination: opens it there, or closes it when it already shows
 * that destination.
 *
 * @property title Human-readable name.
 */
class ShowSidebarCommand(
	override val title: String,
) : Command {
	override val id: String
		get() = ID

	override val argumentSchema: CommandArgumentSchema
		get() = SCHEMA

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean {
		val destination = arguments.text(PARAM_DESTINATION) ?: return false
		return context.capability<SidebarNavigator>()?.hasDestination(destination) == true
	}

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		val destination = arguments.text(PARAM_DESTINATION) ?: return
		val navigator = context.capability<SidebarNavigator>() ?: return
		if (navigator.isOpenOn(destination)) {
			navigator.close()
		} else {
			navigator.open(destination)
		}
	}

	/** Command ID and argument names. */
	companion object {
		/** ID that key bindings refer to. */
		const val ID = "ide.command.sidebar.show"

		/** Argument naming the sidebar action ID to show. */
		const val PARAM_DESTINATION = "destination"

		private val SCHEMA =
			CommandArgumentSchema(
				listOf(CommandParameter(PARAM_DESTINATION, CommandParameterType.Text, isRequired = true)),
			)
	}
}
