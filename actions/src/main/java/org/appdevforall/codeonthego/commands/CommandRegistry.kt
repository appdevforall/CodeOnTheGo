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

import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.internal.DefaultActionsRegistry
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves a bound ID to a [Command]: a registered command if one holds the
 * ID, otherwise the existing action with that ID wrapped as a command.
 *
 * Commands may not take an ID that belongs to an action, so a binding never
 * changes meaning when a plugin registers an action later.
 *
 * @param actions Where fallback actions are looked up.
 * @param runner How a wrapped action is executed.
 */
class CommandRegistry(
	private val actions: ActionLookup,
	private val runner: ActionRunner,
) {
	private val commands = ConcurrentHashMap<String, Command>()
	private val reportedShadowedIds = ConcurrentHashMap.newKeySet<String>()

	/**
	 * Registers [command], replacing any earlier command with the same ID.
	 *
	 * @return False, leaving the registry unchanged, if an action already uses
	 * the command's ID.
	 */
	fun register(command: Command): Boolean {
		if (actions.find(command.id) != null) {
			log.error("Command id collides with an action id: {}", command.id)
			return false
		}
		commands[command.id] = command
		return true
	}

	/** Removes the command with [id], if any. Actions are unaffected. */
	fun unregister(id: String) {
		commands.remove(id)
		reportedShadowedIds.remove(id)
	}

	/** Returns the registered commands, without the actions [find] falls back to. */
	fun commands(): List<Command> = commands.values.toList()

	/**
	 * Returns the command registered under [id], else the action with that ID
	 * wrapped as a command, else null.
	 */
	fun find(id: String): Command? {
		val action = actions.find(id)
		val command = commands[id]
		if (command != null) {
			if (action != null && reportedShadowedIds.add(id)) {
				log.error("Command shadows an action with the same id: {}", id)
			}
			return command
		}
		return action?.let { ActionItemCommand(it, runner) }
	}

	companion object {
		private val log = LoggerFactory.getLogger(CommandRegistry::class.java)

		/** The process-wide registry, backed by [ActionsRegistry]. */
		val instance: CommandRegistry by lazy {
			CommandRegistry(
				actions =
					ActionLookup { id ->
						val registry = ActionsRegistry.getInstance()
						ActionItem.Location.entries
							.asSequence()
							.mapNotNull { registry.findAction(it, id) }
							.firstOrNull()
					},
				runner =
					ActionRunner { action, data ->
						val registry = ActionsRegistry.getInstance()
						if (registry is DefaultActionsRegistry) {
							registry.executeAction(action, data)
						} else {
							log.warn("ActionsRegistry is not DefaultActionsRegistry, cannot run {}", action.id)
						}
					},
			)
		}
	}
}
