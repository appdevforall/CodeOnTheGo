package org.appdevforall.codeonthego.security

import android.app.Activity
import android.os.Looper
import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What a rehearsal answers Settings, which turns the feature on only for RESULT_OK. */
@RunWith(RobolectricTestRunner::class)
class PracticeResultTest {
	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	private fun Activity.tap(
		upTime: Long,
		end: Int = MotionEvent.ACTION_UP,
	) {
		val down = upTime - 50
		val fingers = listOf(100f to 300f, 200f to 300f, 300f to 300f)
		dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, down, down, fingers.take(1)))
		dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, down, down + 5, fingers.take(2), actionIndex = 1))
		dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, down, down + 10, fingers, actionIndex = 2))
		dispatchTouchEvent(event(end, down, upTime, fingers.take(1)))
	}

	private fun Activity.result() = shadowOf(this).resultCode

	@Test
	fun `the Instant Hide rehearsal succeeds once both gestures are made, not after the first`() {
		val screen = Robolectric.buildActivity(HidePracticeActivity::class.java).setup().get()

		screen.tap(1_000)
		shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
		assertThat(screen.result()).isEqualTo(Activity.RESULT_CANCELED)

		screen.tap(5_000)
		screen.tap(5_800)
		idle()
		assertThat(screen.result()).isEqualTo(Activity.RESULT_OK)
	}

	@Test
	fun `the Instant Hide rehearsal fails when the phone takes the three-finger touches`() {
		val screen = Robolectric.buildActivity(HidePracticeActivity::class.java).setup().get()

		for (i in 1..4) screen.tap(i * 1_000L, end = MotionEvent.ACTION_CANCEL)
		screen.finish()

		assertThat(screen.result()).isEqualTo(Activity.RESULT_CANCELED)
	}

	@Test
	fun `the Instant Wipe rehearsal succeeds once the circle is made, and fails when it is left before`() {
		val left = Robolectric.buildActivity(WipePracticeActivity::class.java).setup().get()
		left.finish()
		assertThat(left.result()).isEqualTo(Activity.RESULT_CANCELED)

		val screen = Robolectric.buildActivity(WipePracticeActivity::class.java).setup().get()
		val center = screen.resources.displayMetrics.widthPixels / 2f
		val points =
			(0..60).map { i ->
				val angle = 2 * PI * i / 60
				center + 0.9f * center * cos(angle).toFloat() to center + 0.9f * center * sin(angle).toFloat()
			}
		screen.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(points.first())))
		for (i in 1..60) screen.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 0, i * 20L, listOf(points[i])))
		screen.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 0, 1_210, listOf(points.last())))
		idle()

		assertThat(screen.result()).isEqualTo(Activity.RESULT_OK)
	}
}
