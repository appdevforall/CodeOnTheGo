package org.appdevforall.codeonthego.commands

/**
 * Closes the first showing [Dismissible] in the order the screen lists them, one per press.
 * Disabled when nothing is showing, so the key falls through to the screen's own handling.
 *
 * @property title Human-readable name.
 */
class DismissCommand(
	override val title: String,
) : Command {
	override val id: String
		get() = ID

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean = context.capabilities<Dismissible>().any { it.isShowing }

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		context.capabilities<Dismissible>().firstOrNull { it.isShowing }?.dismiss()
	}

	/** Command ID. */
	companion object {
		/** ID that key bindings refer to. */
		const val ID = "ide.command.dismiss"
	}
}
