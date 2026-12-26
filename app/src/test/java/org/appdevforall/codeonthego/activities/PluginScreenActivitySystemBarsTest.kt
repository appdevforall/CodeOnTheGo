package org.appdevforall.codeonthego.activities

import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class PluginScreenActivitySystemBarsTest {
	@Test
	fun `plugin screens draw dark system bar icons in light mode`() {
		val bars = systemBarsOfPluginScreen()

		assertThat(bars.isAppearanceLightStatusBars).isTrue()
		assertThat(bars.isAppearanceLightNavigationBars).isTrue()
	}

	@Test
	@Config(qualifiers = "night")
	fun `plugin screens draw light system bar icons in dark mode`() {
		val bars = systemBarsOfPluginScreen()

		assertThat(bars.isAppearanceLightStatusBars).isFalse()
		assertThat(bars.isAppearanceLightNavigationBars).isFalse()
	}

	private fun systemBarsOfPluginScreen(): WindowInsetsControllerCompat {
		val window =
			Robolectric
				.buildActivity(PluginScreenActivity::class.java)
				.create()
				.get()
				.window
		return WindowCompat.getInsetsController(window, window.decorView)
	}
}
