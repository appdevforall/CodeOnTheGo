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

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.commands.CommandArgumentValidation.Invalid
import com.itsaky.androidide.commands.CommandArgumentValidation.Valid
import com.itsaky.androidide.commands.CommandParameterType.Flag
import com.itsaky.androidide.commands.CommandParameterType.OneOf
import com.itsaky.androidide.commands.CommandParameterType.Text
import com.itsaky.androidide.commands.CommandParameterType.WholeNumber
import org.junit.Test

class CommandArgumentSchemaTest {

	private val schema = CommandArgumentSchema(
		listOf(
			CommandParameter("destination", Text, isRequired = true),
			CommandParameter("count", WholeNumber, isRequired = false),
			CommandParameter("tab", OneOf(setOf("buildOutput", "ideLogs")), isRequired = false),
			CommandParameter("wrap", Flag, isRequired = false),
		),
	)

	@Test
	fun validArgumentsAreReturnedTyped() {
		val result = schema.validate(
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
