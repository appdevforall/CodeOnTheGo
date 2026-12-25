/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.commands

import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem

/**
 * Adapts an existing [ActionItem] to the [Command] interface so that bindings
 * can target actions without a hand-written command for each.
 */
internal class ActionItemCommand(
	private val action: ActionItem,
	private val runner: ActionRunner,
) : Command {
	override val id: String
		get() = action.id

	override val title: String
		get() = action.label

	override val argumentSchema: CommandArgumentSchema
		get() = CommandArgumentSchema.NONE

	override fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean {
		action.prepare(context.actionData)
		return action.enabled
	}

	override fun run(
		context: CommandContext,
		arguments: CommandArguments,
	) {
		runner.run(action, context.actionData)
	}
}

/** Finds an [ActionItem] by its ID. */
fun interface ActionLookup {
	/** Returns the action with [id], or null if none is registered. */
	fun find(id: String): ActionItem?
}

/** Executes an [ActionItem] the way the actions registry would. */
fun interface ActionRunner {
	/** Runs [action] with [data]. */
	fun run(
		action: ActionItem,
		data: ActionData,
	)
}
