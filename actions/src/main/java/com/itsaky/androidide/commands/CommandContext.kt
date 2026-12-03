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
package com.itsaky.androidide.commands

import com.itsaky.androidide.actions.ActionData

/**
 * What a [Command] can see during one dispatch.
 *
 * @property actionData The editor state at dispatch time.
 */
class CommandContext(
	val actionData: ActionData,
	private val capabilities: List<Any>,
) {

	/** Returns the first capability that is an instance of [type], or null. */
	fun <T : Any> capability(type: Class<T>): T? =
		capabilities.firstOrNull { type.isInstance(it) }?.let(type::cast)

	/** Returns every capability that is an instance of [type], in construction order. */
	fun <T : Any> capabilities(type: Class<T>): List<T> =
		capabilities.filter { type.isInstance(it) }.map { type.cast(it)!! }
}

/** Returns the first capability of type [T], or null. */
inline fun <reified T : Any> CommandContext.capability(): T? = capability(T::class.java)

/** Returns every capability of type [T], in construction order. */
inline fun <reified T : Any> CommandContext.capabilities(): List<T> = capabilities(T::class.java)
