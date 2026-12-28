package org.appdevforall.codeonthego.commands

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: the show-sidebar command opens the editor sidebar on the requested destination, and
 * closes it when it is already open there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShowSidebarCommandTest {
	private class FakeSidebarNavigator(
		private val destinations: Set<String>,
	) : SidebarNavigator {
		var openOn: String? = null

		override fun hasDestination(destination: String): Boolean = destination in destinations

		override fun isOpenOn(destination: String): Boolean = openOn == destination

		override fun open(destination: String) {
			openOn = destination
		}

		override fun close() {
			openOn = null
		}
	}

	private val command = ShowSidebarCommand(title = "Show sidebar")
	private val navigator = FakeSidebarNavigator(setOf(FILE_TREE, OUTLINE))

	private fun contextWith(capabilities: List<Any>): CommandContext =
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), capabilities)

	private fun argumentsFor(destination: String): CommandArguments {
		val validation = command.argumentSchema.validate(mapOf(ShowSidebarCommand.PARAM_DESTINATION to destination))
		return (validation as CommandArgumentValidation.Valid).arguments
	}

	@Test
	fun opensWhenClosed() {
		command.run(contextWith(listOf(navigator)), argumentsFor(FILE_TREE))

		assertThat(navigator.openOn).isEqualTo(FILE_TREE)
	}

	@Test
	fun closesWhenOpenOnSameDestination() {
		navigator.openOn = FILE_TREE

		command.run(contextWith(listOf(navigator)), argumentsFor(FILE_TREE))

		assertThat(navigator.openOn).isNull()
	}

	@Test
	fun opensWhenOpenOnOtherDestination() {
		navigator.openOn = OUTLINE

		command.run(contextWith(listOf(navigator)), argumentsFor(FILE_TREE))

		assertThat(navigator.openOn).isEqualTo(FILE_TREE)
	}

	@Test
	fun disabledWithoutNavigator() {
		assertThat(command.isEnabled(contextWith(emptyList()), argumentsFor(FILE_TREE))).isFalse()
	}

	@Test
	fun disabledForUnknownDestination() {
		assertThat(command.isEnabled(contextWith(listOf(navigator)), argumentsFor("unknown"))).isFalse()
	}

	@Test
	fun enabledForKnownDestination() {
		assertThat(command.isEnabled(contextWith(listOf(navigator)), argumentsFor(FILE_TREE))).isTrue()
	}

	@Test
	fun requiresDestinationArgument() {
		assertThat(command.argumentSchema.validate(emptyMap()))
			.isInstanceOf(CommandArgumentValidation.Invalid::class.java)
	}

	private companion object {
		const val FILE_TREE = "fileTree"
		const val OUTLINE = "outline"
	}
}
