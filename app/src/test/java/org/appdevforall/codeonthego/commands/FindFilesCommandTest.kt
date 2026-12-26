package org.appdevforall.codeonthego.commands

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: find files opens the sidebar on the file tree and then opens its search, and never
 * closes anything, even when the search is already open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FindFilesCommandTest {
	private val calls = mutableListOf<String>()

	private val navigator =
		object : SidebarNavigator {
			override fun hasDestination(destination: String): Boolean = true

			override fun isOpenOn(destination: String): Boolean = true

			override fun open(destination: String) {
				calls += "open:$destination"
			}

			override fun close() {
				calls += "close"
			}
		}

	private class RecordingFileSearchController(
		private val calls: MutableList<String>,
	) : FileSearchController {
		override var isSearchOpen: Boolean = false

		override fun openSearch() {
			calls += "openSearch"
			isSearchOpen = true
		}

		override fun closeSearch() {
			calls += "closeSearch"
			isSearchOpen = false
		}
	}

	private val search = RecordingFileSearchController(calls)
	private val command = FindFilesCommand(title = "Find files")

	private fun contextWith(capabilities: List<Any>): CommandContext =
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), capabilities)

	@Test
	fun findFilesOpensDrawerOnFileTreeThenSearch() {
		command.run(contextWith(listOf(navigator, search)), CommandArguments.EMPTY)

		assertThat(calls).containsExactly("open:${FileTreeSidebarAction.ID}", "openSearch").inOrder()
	}

	@Test
	fun findFilesNeverCloses() {
		search.isSearchOpen = true

		command.run(contextWith(listOf(navigator, search)), CommandArguments.EMPTY)

		assertThat(calls).containsExactly("open:${FileTreeSidebarAction.ID}", "openSearch").inOrder()
	}

	@Test
	fun findFilesDisabledWithoutCapabilities() {
		assertThat(command.isEnabled(contextWith(emptyList()), CommandArguments.EMPTY)).isFalse()
		assertThat(command.isEnabled(contextWith(listOf(navigator)), CommandArguments.EMPTY)).isFalse()
		assertThat(command.isEnabled(contextWith(listOf(search)), CommandArguments.EMPTY)).isFalse()
	}

	@Test
	fun findFilesEnabledWithNavigatorAndSearch() {
		assertThat(command.isEnabled(contextWith(listOf(navigator, search)), CommandArguments.EMPTY)).isTrue()
	}
}
