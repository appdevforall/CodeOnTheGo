package org.appdevforall.codeonthego.idetooltips

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ActiveTooltipTest {
	private fun window(): View =
		Robolectric
			.buildActivity(Activity::class.java)
			.setup()
			.get()
			.window.decorView

	private fun tooltipOver(root: View): PopupWindow =
		PopupWindow(TextView(root.context), 100, 100).also {
			it.showAtLocation(root, Gravity.NO_GRAVITY, 0, 0)
			ActiveTooltip.shown(it, root)
		}

	@Test
	fun givenATooltipOverAWindow_whenDismissedOverThatWindow_thenItCloses() {
		val root = window()
		val tooltip = tooltipOver(root)

		ActiveTooltip.dismissOver(root)

		assertFalse(tooltip.isShowing)
	}

	@Test
	fun givenATooltipOverAWindow_whenDismissedOverAnotherWindow_thenItStays() {
		val tooltip = tooltipOver(window())

		ActiveTooltip.dismissOver(window())

		assertTrue(tooltip.isShowing)
	}

	@Test
	fun givenADismissedTooltip_whenItsWindowIsLaterHidden_thenTheTooltipIsNotTouched() {
		val root = window()
		val tooltip = tooltipOver(root)
		tooltip.dismiss()
		ActiveTooltip.dismissed(tooltip)
		// Shown again without being recorded, so only a stale record could dismiss it.
		tooltip.showAtLocation(root, Gravity.NO_GRAVITY, 0, 0)

		ActiveTooltip.dismissOver(root)

		assertTrue(tooltip.isShowing)
	}

	@Test
	fun givenATooltip_whenAnotherTooltipIsDismissed_thenItIsStillDismissedOverItsWindow() {
		val root = window()
		val tooltip = tooltipOver(root)
		val other = PopupWindow(TextView(root.context), 100, 100)

		ActiveTooltip.dismissed(other)
		ActiveTooltip.dismissOver(root)

		assertFalse(tooltip.isShowing)
	}
}
