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

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.commands.CommandArgumentValidation.Invalid
import org.appdevforall.codeonthego.commands.CommandArgumentValidation.Valid
import org.appdevforall.codeonthego.commands.CommandParameterType.Flag
import org.appdevforall.codeonthego.commands.CommandParameterType.OneOf
import org.appdevforall.codeonthego.commands.CommandParameterType.Text
import org.appdevforall.codeonthego.commands.CommandParameterType.WholeNumber
import org.junit.Test

class CommandArgumentSchemaTest {
	private val schema =
		CommandArgumentSchema(
			listOf(
				CommandParameter("destination", Text, isRequired = true),
				CommandParameter("count", WholeNumber, isRequired = false),
				CommandParameter("tab", OneOf(setOf("buildOutput", "ideLogs")), isRequired = false),
				CommandParameter("wrap", Flag, isRequired = false),
			),
		)

	@Test
	fun validArgumentsAreReturnedTyped() {
		val result =
			schema.validate(
				mapOf("destination" to "x", "count" to 3.0, "tab" to "ideLogs", "wrap" to true),
			)

		assertThat(result).isInstanceOf(Valid::class.java)
		val arguments = (result as Valid).arguments
		assertThat(arguments.text("destination")).isEqualTo("x")
		assertThat(arguments.wholeNumber("count")).isEqualTo(3L)
		assertThat(arguments.text("tab")).isEqualTo("ideLogs")
		assertThat(arguments.flag("wrap")).isTrue()
	}

	@Test
	fun missingRequiredArgumentIsInvalid() {
		val result = schema.validate(emptyMap())

		assertThat(result).isInstanceOf(Invalid::class.java)
		assertThat((result as Invalid).reason).contains("destination")
	}

	@Test
	fun unknownArgumentIsInvalid() {
		val result = schema.validate(mapOf("destination" to "x", "bogus" to 1))

		assertThat(result).isInstanceOf(Invalid::class.java)
		assertThat((result as Invalid).reason).contains("bogus")
	}

	@Test
	fun wrongTypeIsInvalid() {
		assertThat(schema.validate(mapOf("destination" to 5))).isInstanceOf(Invalid::class.java)
	}

	@Test
	fun fractionalNumberIsNotWhole() {
		val result = schema.validate(mapOf("destination" to "x", "count" to 2.5))

		assertThat(result).isInstanceOf(Invalid::class.java)
	}

	// Requirement: a whole number that does not fit in a Long is rejected, not clamped to Long.MAX_VALUE.
	@Test
	fun wholeNumberBeyondLongRangeIsInvalid() {
		assertThat(schema.validate(mapOf("destination" to "x", "count" to 1e20))).isInstanceOf(Invalid::class.java)
		assertThat(schema.validate(mapOf("destination" to "x", "count" to -1e20))).isInstanceOf(Invalid::class.java)
		assertThat(schema.validate(mapOf("destination" to "x", "count" to 9.223372036854775807E18)))
			.isInstanceOf(Invalid::class.java)
	}

	@Test
	fun longExtremesAreAcceptedExactly() {
		val max = schema.validate(mapOf("destination" to "x", "count" to Long.MAX_VALUE)) as Valid
		val min = schema.validate(mapOf("destination" to "x", "count" to Long.MIN_VALUE.toDouble())) as Valid

		assertThat(max.arguments.wholeNumber("count")).isEqualTo(Long.MAX_VALUE)
		assertThat(min.arguments.wholeNumber("count")).isEqualTo(Long.MIN_VALUE)
	}

	@Test
	fun valueOutsideOneOfIsInvalid() {
		val result = schema.validate(mapOf("destination" to "x", "tab" to "filetre"))

		assertThat(result).isInstanceOf(Invalid::class.java)
		assertThat((result as Invalid).reason).contains("filetre")
	}

	@Test
	fun noneSchemaRejectsAnyArgument() {
		assertThat(CommandArgumentSchema.NONE.validate(mapOf("a" to 1)))
			.isInstanceOf(Invalid::class.java)
		assertThat(CommandArgumentSchema.NONE.validate(emptyMap()))
			.isInstanceOf(Valid::class.java)
	}
}
