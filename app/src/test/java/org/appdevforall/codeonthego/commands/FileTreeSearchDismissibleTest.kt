package org.appdevforall.codeonthego.commands

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.sidebar.FileTreeSidebarAction
import org.junit.Test

/**
 * Requirement: Esc closes one thing per press. With the file tree search open in the start
 * drawer, the first Esc closes only the search and the next Esc closes the drawer.
 */
class FileTreeSearchDismissibleTest {
	private class FakeSidebar(
		var openOn: String?,
	) : SidebarNavigator {
		override fun hasDestination(destination: String): Boolean = true

		override fun isOpenOn(destination: String): Boolean = openOn == destination

		override fun open(destination: String) {
			openOn = destination
		}

		override fun close() {
			openOn = null
		}
	}

	private class FakeFileSearch(
		override var isSearchOpen: Boolean,
	) : FileSearchController {
		override fun openSearch() {
			isSearchOpen = true
		}

		override fun closeSearch() {
			isSearchOpen = false
		}
	}

	private val sidebar = FakeSidebar(openOn = FileTreeSidebarAction.ID)
	private val search = FakeFileSearch(isSearchOpen = true)
	private val searchEntry = FileTreeSearchDismissible(sidebar, search)

	private val drawerEntry =
		object : Dismissible {
			override val isShowing: Boolean
				get() = sidebar.openOn != null

			override fun dismiss() = sidebar.close()
		}

	private fun pressEscape() {
		listOf(searchEntry, drawerEntry).first { it.isShowing }.dismiss()
	}

	@Test
	fun firstEscapeClosesSearchAndLeavesDrawerOpen() {
		pressEscape()

		assertThat(search.isSearchOpen).isFalse()
		assertThat(sidebar.isOpenOn(FileTreeSidebarAction.ID)).isTrue()
	}

	@Test
	fun secondEscapeClosesDrawer() {
		pressEscape()
		pressEscape()

		assertThat(sidebar.openOn).isNull()
	}

	@Test
	fun notShowingWhenDrawerShowsAnotherDestination() {
		sidebar.openOn = "ide.editor.sidebar.terminal"

		assertThat(searchEntry.isShowing).isFalse()
	}
}
