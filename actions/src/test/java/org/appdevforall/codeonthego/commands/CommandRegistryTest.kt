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

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CommandRegistryTest {
	private class FakeAction(
		override val id: String,
		private val enabledAfterPrepare: Boolean = true,
	) : ActionItem {
		override var label: String = id
		override var visible: Boolean = true
		override var enabled: Boolean = true
		override var icon: Drawable? = null
		override var requiresUIThread: Boolean = false
		override var location: ActionItem.Location = ActionItem.Location.EDITOR_TOOLBAR

		override fun prepare(data: ActionData) {
			enabled = enabledAfterPrepare
		}

		override suspend fun execAction(data: ActionData): Any = true
	}

	private class FakeCommand(
		override val id: String,
	) : Command {
		override val title: String = id

		override fun isEnabled(
			context: CommandContext,
			arguments: CommandArguments,
		) = true

		override fun run(
			context: CommandContext,
			arguments: CommandArguments,
		) = Unit
	}

	private class MapActionLookup : ActionLookup {
		val actions = mutableMapOf<String, ActionItem>()

		override fun find(id: String): ActionItem? = actions[id]
	}

	private class RecordingActionRunner : ActionRunner {
		val runs = mutableListOf<Pair<String, ActionData>>()

		override fun run(
			action: ActionItem,
			data: ActionData,
		) {
			runs += action.id to data
		}
	}

	private val lookup = MapActionLookup()
	private val runner = RecordingActionRunner()
	private val registry = CommandRegistry(lookup, runner)

	private fun contextOf(): CommandContext {
		val androidContext = ApplicationProvider.getApplicationContext<Context>()
		return CommandContext(ActionData.create(androidContext), emptyList())
	}

	@Test
	fun registeredCommandIsFoundBeforeAction() {
		val command = FakeCommand("a")

		assertThat(registry.register(command)).isTrue()

		assertThat(registry.find("a")).isSameInstanceAs(command)
	}

	@Test
	fun unregisteredIdFallsBackToWrappedAction() {
		lookup.actions["x"] = FakeAction("x")
		val context = contextOf()

		val command = registry.find("x")!!
		command.run(context, CommandArguments.EMPTY)

		assertThat(command.id).isEqualTo("x")
		assertThat(runner.runs).containsExactly("x" to context.actionData)
	}

	@Test
	fun wrappedActionEnabledReflectsPrepare() {
		lookup.actions["x"] = FakeAction("x", enabledAfterPrepare = false)

		val command = registry.find("x")!!

		assertThat(command.isEnabled(contextOf(), CommandArguments.EMPTY)).isFalse()
	}

	/** Requirement: a wrapped action is enabled exactly when its prepare enables it. */
	@Test
	fun wrappedActionEnabledWhenPrepareEnables() {
		val action = FakeAction("x", enabledAfterPrepare = true).apply { enabled = false }
		lookup.actions["x"] = action

		val command = registry.find("x")!!

		assertThat(command.isEnabled(contextOf(), CommandArguments.EMPTY)).isTrue()
	}

	@Test
	fun wrappedActionAcceptsNoArguments() {
		lookup.actions["x"] = FakeAction("x")

		val validation = registry.find("x")!!.argumentSchema.validate(mapOf("k" to "v"))

		assertThat(validation).isInstanceOf(CommandArgumentValidation.Invalid::class.java)
	}

	@Test
	fun reRegisteringReplaces() {
		val second = FakeCommand("a")
		registry.register(FakeCommand("a"))

		assertThat(registry.register(second)).isTrue()

		assertThat(registry.find("a")).isSameInstanceAs(second)
	}

	@Test
	fun registeringAnActionIdIsRejected() {
		lookup.actions["x"] = FakeAction("x")

		assertThat(registry.register(FakeCommand("x"))).isFalse()

		assertThat(registry.find("x")).isNotInstanceOf(FakeCommand::class.java)
		assertThat(registry.find("x")!!.id).isEqualTo("x")
	}

	@Test
	fun actionRegisteredLaterLosesToCommand() {
		val command = FakeCommand("y")
		registry.register(command)
		lookup.actions["y"] = FakeAction("y")

		assertThat(registry.find("y")).isSameInstanceAs(command)
	}

	@Test
	fun unknownIdIsNull() {
		assertThat(registry.find("nope")).isNull()
	}
}
