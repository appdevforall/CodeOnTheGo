package com.itsaky.androidide.floating.window

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** ADFA-7440: floating windows stay between the status bar and the navigation bar. */
class SafeWindowAreaTest {
	// 1080x2400 portrait: 80px status bar, 120px bottom navigation bar.
	private val portrait = SafeWindowArea.fromDisplayAndInsets(1080, 2400, 0, 80, 0, 120)

	// The same display in landscape: status bar on top, navigation bar on the right.
	private val landscapeRightNav = SafeWindowArea.fromDisplayAndInsets(2400, 1080, 0, 80, 120, 0)

	@Test
	fun `maximize fills exactly the area between the bars`() {
		assertThat(portrait.asBounds()).isEqualTo(WindowBounds(0, 80, 1080, 2200))
	}

	@Test
	fun `drag past the bottom stops above the navigation bar`() {
		val window = WindowBounds(100, 1500, 600, 400)

		val moved = portrait.clampDrag(window, dx = 0f, dy = 5000f)

		assertThat(moved.y + moved.height).isEqualTo(2400 - 120)
	}

	@Test
	fun `drag past the top stops below the status bar`() {
		val moved = portrait.clampDrag(WindowBounds(100, 500, 600, 400), dx = 0f, dy = -5000f)

		assertThat(moved.y).isEqualTo(80)
	}

	@Test
	fun `landscape drag stops short of a side navigation bar`() {
		val moved = landscapeRightNav.clampDrag(WindowBounds(100, 200, 600, 400), dx = 5000f, dy = 0f)

		assertThat(moved.x + moved.width).isEqualTo(2400 - 120)
	}

	@Test
	fun `resize stops at the navigation bar and screen edge`() {
		val resized =
			portrait.clampResize(
				WindowBounds(100, 1500, 600, 400),
				dw = 5000f,
				dh = 5000f,
				minWidth = 200,
				minHeight = 140,
			)

		assertThat(resized.x + resized.width).isEqualTo(1080)
		assertThat(resized.y + resized.height).isEqualTo(2280)
	}

	@Test
	fun `resize keeps the minimum size`() {
		val resized =
			portrait.clampResize(
				WindowBounds(100, 500, 600, 400),
				dw = -5000f,
				dh = -5000f,
				minWidth = 200,
				minHeight = 140,
			)

		assertThat(resized.width).isEqualTo(200)
		assertThat(resized.height).isEqualTo(140)
	}

	@Test
	fun `after rotation a portrait window is fitted into the landscape area`() {
		val portraitWindow = WindowBounds(100, 1600, 900, 700)

		val fitted = landscapeRightNav.clampBounds(portraitWindow, minWidth = 200, minHeight = 140)

		assertThat(fitted.y).isAtLeast(80)
		assertThat(fitted.y + fitted.height).isAtMost(1080)
		assertThat(fitted.x + fitted.width).isAtMost(2400 - 120)
	}

	@Test
	fun `legacy portrait uses usable size with status bar inset`() {
		val area =
			SafeWindowArea.fromLegacyDisplay(
				usableWidth = 720,
				usableHeight = 1184,
				statusBarHeight = 48,
			)

		assertThat(area).isEqualTo(SafeWindowArea(left = 0, top = 48, right = 720, bottom = 1184))
	}

	@Test
	fun `legacy landscape uses usable width without double-offsetting a left nav bar`() {
		val area =
			SafeWindowArea.fromLegacyDisplay(
				usableWidth = 1184,
				usableHeight = 720,
				statusBarHeight = 48,
			)

		assertThat(area).isEqualTo(SafeWindowArea(left = 0, top = 48, right = 1184, bottom = 720))
	}

	@Test
	fun `initial bounds sit inside the area for every cascade step`() {
		repeat(8) { index ->
			val bounds = InitialBounds.cascaded(portrait, density = 3f, index = index)

			assertThat(bounds.y).isAtLeast(80)
			assertThat(bounds.y + bounds.height).isAtMost(2280)
			assertThat(bounds.x + bounds.width).isAtMost(1080)
		}
	}
}
