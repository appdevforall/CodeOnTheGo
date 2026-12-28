package org.appdevforall.codeonthego.utils

import android.app.Application
import androidx.navigation.NavDestination
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.utils.EditorSidebarActions.needsNavigation
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Navigating to the sidebar destination already on top replaces its fragment with a fresh
 * instance (launchSingleTop), which threw away the file tree search find files had just opened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SidebarNavigationTest {
	private fun destination(route: String): NavDestination = NavDestination("fragment").apply { this.route = route }

	@Test
	fun currentDestinationIsNotNavigatedAgain() {
		assertThat(needsNavigation(destination("fileTree"), "fileTree")).isFalse()
	}

	@Test
	fun otherDestinationIsNavigated() {
		assertThat(needsNavigation(destination("outline"), "fileTree")).isTrue()
	}

	@Test
	fun noCurrentDestinationIsNavigated() {
		assertThat(needsNavigation(null, "fileTree")).isTrue()
	}
}
