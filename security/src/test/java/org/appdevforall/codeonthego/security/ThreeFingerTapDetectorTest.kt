/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.security

import android.content.Context
import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ThreeFingerTapDetectorTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	/**
	 * Feeds a complete three-finger tap: first pointer down, two more down, then up at [upTime], or, when
	 * [taken], a cancel with all three still down, as from a phone that takes the touch for a gesture of its own.
	 */
	private fun feedThreeFingerTap(
		detector: GestureDetectorHelper.ThreeFingerTapDetector,
		downTime: Long,
		upTime: Long,
		moveToForFirstPointer: Pair<Float, Float>? = null,
		taken: Boolean = false,
	) {
		val p1 = 100f to 100f
		val p2 = 200f to 100f
		val p3 = 300f to 100f
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, downTime, downTime, listOf(p1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, downTime, downTime + 5, listOf(p1, p2), actionIndex = 1))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, downTime, downTime + 10, listOf(p1, p2, p3), actionIndex = 2))
		if (moveToForFirstPointer != null) {
			detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, downTime, downTime + 15, listOf(moveToForFirstPointer, p2, p3)))
		}
		val end = if (taken) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
		detector.onTouchEvent(event(end, downTime, upTime, if (taken) listOf(p1, p2, p3) else listOf(p1)))
	}

	private fun landThreeFingers(
		detector: GestureDetectorHelper.ThreeFingerTapDetector,
		downTime: Long,
		at: List<Pair<Float, Float>>,
	) {
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, downTime, downTime, at.take(1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, downTime, downTime + 5, at.take(2), actionIndex = 1))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, downTime, downTime + 10, at, actionIndex = 2))
	}

	@Test
	fun `three-finger tap within duration and drift bounds is detected`() {
		var detectedAt = -1L
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detectedAt = it }
		feedThreeFingerTap(detector, downTime = 1_000, upTime = 1_300) // 300ms
		assertThat(detectedAt).isEqualTo(1_300L)
	}

	@Test
	fun `tap at exactly the max duration is still detected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		feedThreeFingerTap(detector, downTime = 0, upTime = GestureDetectorHelper.MAX_TAP_DURATION_MS)
		assertThat(detected).isTrue()
	}

	@Test
	fun `tap longer than the max duration is rejected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		feedThreeFingerTap(detector, downTime = 0, upTime = GestureDetectorHelper.MAX_TAP_DURATION_MS + 1)
		assertThat(detected).isFalse()
	}

	@Test
	fun `tap with excessive pointer drift is rejected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		// density is 1.0 under Robolectric default, so drift > MAX_TAP_DRIFT_DP px trips the guard.
		val driftedX = 100f + GestureDetectorHelper.MAX_TAP_DRIFT_DP + 10f
		feedThreeFingerTap(detector, downTime = 0, upTime = 300, moveToForFirstPointer = driftedX to 100f)
		assertThat(detected).isFalse()
	}

	@Test
	fun `the drift limit follows a display size change after the detector was made`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		val metrics = context.resources.displayMetrics
		val density = metrics.density
		try {
			// Made at density 1, then the display size grows to density 2: a drift of one and a half times
			// the old limit is within the new one.
			metrics.density = 2f
			val driftedX = 100f + GestureDetectorHelper.MAX_TAP_DRIFT_DP * 1.5f
			feedThreeFingerTap(detector, downTime = 0, upTime = 300, moveToForFirstPointer = driftedX to 100f)
		} finally {
			metrics.density = density
		}
		assertThat(detected).isTrue()
	}

	@Test
	fun `a three-finger touch the phone takes away is detected`() {
		var detectedAt = -1L
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detectedAt = it }
		feedThreeFingerTap(detector, downTime = 1_000, upTime = 1_016, taken = true)
		assertThat(detectedAt).isEqualTo(1_016L)
	}

	@Test
	fun `a cancel after the lift does not count the tap again`() {
		var detections = 0
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detections++ }
		feedThreeFingerTap(detector, downTime = 0, upTime = 100)
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 300, listOf(100f to 100f)))
		assertThat(detections).isEqualTo(1)
	}

	@Test
	fun `a three-finger touch taken away too late, or after a drift, is rejected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		feedThreeFingerTap(detector, downTime = 0, upTime = GestureDetectorHelper.MAX_TAP_DURATION_MS + 1, taken = true)
		val driftedX = 100f + GestureDetectorHelper.MAX_TAP_DRIFT_DP + 10f
		feedThreeFingerTap(detector, downTime = 5_000, upTime = 5_300, moveToForFirstPointer = driftedX to 100f, taken = true)
		assertThat(detected).isFalse()
	}

	@Test
	fun `a touch taken away after a swipe began is rejected, even when its moves never arrived`() {
		var detections = 0
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detections++ }
		val landed = listOf(100f to 100f, 200f to 100f, 300f to 100f)

		// density is 1.0 under Robolectric. The cancel carries the last positions; no move came before it.
		fun takenAfter(
			downTime: Long,
			drift: Float,
		) {
			landThreeFingers(detector, downTime, landed)
			detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, downTime, downTime + 60, landed.map { (x, y) -> x to y + drift }))
		}

		takenAfter(downTime = 0, drift = GestureDetectorHelper.MAX_TAKEN_TAP_DRIFT_DP + 1f)
		takenAfter(downTime = 1_000, drift = 200f)
		assertThat(detections).isEqualTo(0)

		takenAfter(downTime = 2_000, drift = GestureDetectorHelper.MAX_TAKEN_TAP_DRIFT_DP - 1f)
		assertThat(detections).isEqualTo(1)
	}

	@Test
	fun `a cancel that comes after a finger has lifted is rejected, as when a palm is`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		val landed = listOf(100f to 100f, 200f to 100f, 300f to 100f)
		landThreeFingers(detector, 0, landed)
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_UP, 0, 100, landed, actionIndex = 2))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_UP, 0, 100, landed.take(2), actionIndex = 1))
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 100, landed.take(1)))
		assertThat(detected).isFalse()
	}

	@Test
	fun `a third finger whose landing arrives as the cancel is detected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		val landed = listOf(100f to 100f, 200f to 100f, 300f to 100f)
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, landed.take(1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 5, landed.take(2), actionIndex = 1))
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 10, landed))
		assertThat(detected).isTrue()
	}

	@Test
	fun `one touch counts once, whatever follows the cancel that counted`() {
		var detections = 0
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detections++ }
		val landed = listOf(100f to 100f, 200f to 100f, 300f to 100f, 400f to 100f)
		landThreeFingers(detector, 0, landed.take(3))
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 20, landed.take(3)))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 40, landed, actionIndex = 3))
		detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 250, landed.take(1)))
		assertThat(detections).isEqualTo(1)
	}

	@Test
	fun `a one- or two-finger touch taken away is rejected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		val touches = listOf(100f to 100f, 200f to 100f)
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, touches.take(1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 20, touches.take(1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, touches.take(1)))
		detector.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_005, touches, actionIndex = 1))
		detector.onTouchEvent(event(MotionEvent.ACTION_CANCEL, 1_000, 1_020, touches))
		assertThat(detected).isFalse()
	}

	@Test
	fun `fewer than three pointers is rejected`() {
		var detected = false
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(context) { detected = true }
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(100f to 100f)))
		detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 100, listOf(100f to 100f)))
		assertThat(detected).isFalse()
	}
}
