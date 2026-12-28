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

/** The kind of value a [CommandParameter] accepts. */
sealed interface CommandParameterType {
	/** Any string. */
	data object Text : CommandParameterType

	/** A number with no fractional part. */
	data object WholeNumber : CommandParameterType

	/** A boolean. */
	data object Flag : CommandParameterType

	/**
	 * A string restricted to a fixed set.
	 *
	 * @property values The accepted strings.
	 */
	data class OneOf(
		val values: Set<String>,
	) : CommandParameterType
}

/**
 * One named argument of a [Command].
 *
 * @property name The argument key.
 * @property type The accepted kind of value.
 * @property isRequired Whether validation fails when the argument is absent.
 */
data class CommandParameter(
	val name: String,
	val type: CommandParameterType,
	val isRequired: Boolean,
)

/** Outcome of [CommandArgumentSchema.validate]. */
sealed interface CommandArgumentValidation {
	/** The input matched the schema. */
	data class Valid(
		val arguments: CommandArguments,
	) : CommandArgumentValidation

	/** The input did not match the schema. [reason] names the offending argument. */
	data class Invalid(
		val reason: String,
	) : CommandArgumentValidation
}

/**
 * The arguments a [Command] accepts, and the check for untyped input such as
 * parsed JSON.
 *
 * @property parameters The accepted parameters.
 */
class CommandArgumentSchema(
	val parameters: List<CommandParameter>,
) {
	/**
	 * Checks [raw] against this schema. Numbers may be any [Number]; one with
	 * no fractional part is accepted as a whole number and stored as [Long].
	 */
	fun validate(raw: Map<String, Any?>): CommandArgumentValidation {
		val known = parameters.associateBy { it.name }
		raw.keys.firstOrNull { it !in known }?.let {
			return CommandArgumentValidation.Invalid("Unknown argument '$it'")
		}

		val accepted = mutableMapOf<String, Any>()
		for (parameter in parameters) {
			val value = raw[parameter.name]
			if (value == null) {
				if (parameter.isRequired) {
					return CommandArgumentValidation.Invalid(
						"Missing required argument '${parameter.name}'",
					)
				}
				continue
			}
			val converted =
				convert(parameter.type, value)
					?: return CommandArgumentValidation.Invalid(
						"Argument '${parameter.name}' has an invalid value: $value",
					)
			accepted[parameter.name] = converted
		}
		return CommandArgumentValidation.Valid(CommandArguments(accepted))
	}

	private fun convert(
		type: CommandParameterType,
		value: Any,
	): Any? =
		when (type) {
			CommandParameterType.Text -> value as? String
			CommandParameterType.Flag -> value as? Boolean
			CommandParameterType.WholeNumber -> (value as? Number)?.let(::toWholeNumber)
			is CommandParameterType.OneOf -> (value as? String)?.takeIf { it in type.values }
		}

	private fun toWholeNumber(number: Number): Long? {
		if (number is Long || number is Int || number is Short || number is Byte) return number.toLong()
		val asDouble = number.toDouble()
		// Double.toLong() clamps instead of failing, and 2^63 is the first double past Long.MAX_VALUE.
		val fitsInLong = asDouble >= -TWO_TO_THE_63 && asDouble < TWO_TO_THE_63
		return if (fitsInLong && asDouble == Math.rint(asDouble)) number.toLong() else null
	}

	companion object {
		/** A schema that accepts no arguments. */
		val NONE = CommandArgumentSchema(emptyList())

		private const val TWO_TO_THE_63 = 9.223372036854775808E18
	}
}

/** Arguments that passed [CommandArgumentSchema.validate], read by name. */
class CommandArguments(
	private val values: Map<String, Any>,
) {
	/** Returns the string argument [name], or null if absent. */
	fun text(name: String): String? = values[name] as? String

	/** Returns the whole-number argument [name], or null if absent. */
	fun wholeNumber(name: String): Long? = values[name] as? Long

	/** Returns the flag argument [name], or null if absent. */
	fun flag(name: String): Boolean? = values[name] as? Boolean

	companion object {
		/** No arguments. */
		val EMPTY = CommandArguments(emptyMap())
	}
}
