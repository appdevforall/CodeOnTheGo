package org.appdevforall.codeonthego.commands

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.adapters.EditorBottomSheetTabAdapter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: the show-bottom-panel command expands the editor bottom panel on the named tab, and
 * collapses it when it is already expanded there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShowBottomPanelCommandTest {
	private class FakeBottomPanelController : BottomPanelController {
		var expandedOn: Int? = null

		override fun isExpandedOn(tab: Int): Boolean = expandedOn == tab

		override fun expand(tab: Int) {
			expandedOn = tab
		}

		override fun collapse() {
			expandedOn = null
		}
	}

	private val command = ShowBottomPanelCommand(title = "Show bottom panel")
	private val controller = FakeBottomPanelController()

	private fun contextWith(capabilities: List<Any>): CommandContext =
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), capabilities)

	private fun argumentsFor(tab: String): CommandArguments {
		val validation = command.argumentSchema.validate(mapOf(ShowBottomPanelCommand.PARAM_TAB to tab))
		return (validation as CommandArgumentValidation.Valid).arguments
	}

	@Test
	fun expandsBuildOutput() {
		command.run(contextWith(listOf(controller)), argumentsFor("buildOutput"))

		assertThat(controller.expandedOn).isEqualTo(EditorBottomSheetTabAdapter.TAB_BUILD_OUTPUT)
	}

	@Test
	fun collapsesWhenExpandedOnSameTab() {
		controller.expandedOn = EditorBottomSheetTabAdapter.TAB_BUILD_OUTPUT

		command.run(contextWith(listOf(controller)), argumentsFor("buildOutput"))

		assertThat(controller.expandedOn).isNull()
	}

	@Test
	fun switchesTabWhenExpandedOnOtherTab() {
		controller.expandedOn = EditorBottomSheetTabAdapter.TAB_IDE_LOGS

		command.run(contextWith(listOf(controller)), argumentsFor("buildOutput"))

		assertThat(controller.expandedOn).isEqualTo(EditorBottomSheetTabAdapter.TAB_BUILD_OUTPUT)
	}

	@Test
	fun everyTabNameMapsToItsConstant() {
		val expected =
			mapOf(
				"buildOutput" to EditorBottomSheetTabAdapter.TAB_BUILD_OUTPUT,
				"appLogs" to EditorBottomSheetTabAdapter.TAB_APPLICATION_LOGS,
				"ideLogs" to EditorBottomSheetTabAdapter.TAB_IDE_LOGS,
				"diagnostics" to EditorBottomSheetTabAdapter.TAB_DIAGNOSTICS,
				"searchResults" to EditorBottomSheetTabAdapter.TAB_SEARCH_RESULTS,
				"debugger" to EditorBottomSheetTabAdapter.TAB_DEBUGGER,
				"git" to EditorBottomSheetTabAdapter.TAB_GIT,
				"profiler" to EditorBottomSheetTabAdapter.TAB_PROFILER,
			)

		val actual =
			expected.keys.associateWith { name ->
				val fresh = FakeBottomPanelController()
				command.run(contextWith(listOf(fresh)), argumentsFor(name))
				fresh.expandedOn
			}

		assertThat(actual).containsExactlyEntriesIn(expected)
	}

	@Test
	fun rejectsUnknownTabName() {
		assertThat(command.argumentSchema.validate(mapOf(ShowBottomPanelCommand.PARAM_TAB to "terminal")))
			.isInstanceOf(CommandArgumentValidation.Invalid::class.java)
	}

	@Test
	fun disabledWithoutController() {
		assertThat(command.isEnabled(contextWith(emptyList()), argumentsFor("buildOutput"))).isFalse()
	}

	@Test
	fun enabledWithController() {
		assertThat(command.isEnabled(contextWith(listOf(controller)), argumentsFor("buildOutput"))).isTrue()
	}
}
