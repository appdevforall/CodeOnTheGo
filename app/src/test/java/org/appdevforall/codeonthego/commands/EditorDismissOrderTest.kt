package org.appdevforall.codeonthego.commands

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Requirement: Esc closes the innermost visible thing. The start drawer covers the editor,
 * so while it is open Esc reaches the drawer's entries before the editor's find bar.
 */
class EditorDismissOrderTest {
	private class FakeDismissible(
		override val isShowing: Boolean,
	) : Dismissible {
		override fun dismiss() = Unit
	}

	private val findBar = FakeDismissible(isShowing = true)
	private val fileTreeSearch = FakeDismissible(isShowing = false)
	private val drawer = FakeDismissible(isShowing = true)
	private val bottomPanel = FakeDismissible(isShowing = true)

	private val order =
		EditorDismissOrder(
			editorEntries = listOf(findBar),
			drawerEntries = listOf(fileTreeSearch, drawer),
			screenEntries = listOf(bottomPanel),
		)

	@Test
	fun drawerClosesBeforeHiddenFindBarWhileDrawerOpen() {
		val first = order.whileDrawerOpen().first { it.isShowing }

		assertThat(first).isSameInstanceAs(drawer)
	}

	@Test
	fun findBarClosesFirstWhileDrawerClosed() {
		val first = order.whileDrawerClosed().first { it.isShowing }

		assertThat(first).isSameInstanceAs(findBar)
	}

	@Test
	fun bottomPanelComesLastEitherWay() {
		assertThat(order.whileDrawerOpen().last()).isSameInstanceAs(bottomPanel)
		assertThat(order.whileDrawerClosed().last()).isSameInstanceAs(bottomPanel)
	}
}
