package org.appdevforall.codeonthego.floating.window

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OverlayRootViewTest {
	private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
	private var contentTaps = 0
	private val root =
		OverlayRootView(activity).apply {
			addView(View(activity), FrameLayout.LayoutParams(1000, 1000))
			isContentTouch = { _, _ -> true }
			onContentTap = { contentTaps++ }
		}

	private fun touchDown(
		x: Float,
		y: Float,
	) {
		root.measure(
			View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
		)
		root.layout(0, 0, 1000, 1000)
		val now = SystemClock.uptimeMillis()
		val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
		root.dispatchTouchEvent(event)
		event.recycle()
	}

	// A content tap opens the keyboard. The editor's error box is a view over the content.
	@Test
	fun `a touch on a view over the content is not a content tap`() {
		root.addView(View(activity).apply { translationX = 300f }, FrameLayout.LayoutParams(200, 200))

		touchDown(400f, 100f)
		assertThat(contentTaps).isEqualTo(0)

		touchDown(100f, 100f)
		touchDown(400f, 300f)
		assertThat(contentTaps).isEqualTo(2)
	}
}
