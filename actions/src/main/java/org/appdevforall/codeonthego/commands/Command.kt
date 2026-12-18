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

/**
 * An operation that keyboard shortcuts can be bound to.
 *
 * Commands are looked up by [id] and invoked with arguments validated against
 * [argumentSchema].
 */
interface Command {
	/** Stable identifier that bindings refer to. */
	val id: String

	/** Human-readable name. */
	val title: String

	/** Arguments this command accepts. Defaults to none. */
	val argumentSchema: CommandArgumentSchema
		get() = CommandArgumentSchema.NONE

	/**
	 * Whether the command can run right now. Has no side effects.
	 *
	 * @param context The context of this dispatch.
	 * @param arguments Arguments already validated against [argumentSchema].
	 */
	fun isEnabled(
		context: CommandContext,
		arguments: CommandArguments,
	): Boolean

	/**
	 * Runs the command. Called on the main thread, so it must not block.
	 *
	 * @param context The context of this dispatch.
	 * @param arguments Arguments already validated against [argumentSchema].
	 */
	fun run(
		context: CommandContext,
		arguments: CommandArguments,
	)
}
