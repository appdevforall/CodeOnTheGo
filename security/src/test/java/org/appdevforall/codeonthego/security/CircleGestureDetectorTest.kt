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
import android.graphics.PointF
import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CircleGestureDetectorTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val screenWidth = 1000
	private val centerX = 500f
	private val centerY = 700f

	private var originalWidth = 0

	@Before
	fun fixScreenWidth() {
		// Deterministic width so MIN_CIRCLE_WIDTH_FRACTION (0.70 -> 700px) is predictable.
		originalWidth = context.resources.displayMetrics.widthPixels
		context.resources.displayMetrics.widthPixels = screenWidth
	}

	@After
	fun restoreScreenWidth() {
		context.resources.displayMetrics.widthPixels = originalWidth
	}

	private fun newDetector(onDetected: () -> Unit) = GestureDetectorHelper.CircleGestureDetector(context, onDetected)

	private fun pointAt(
		radius: Float,
		angleDegrees: Double,
		radiusY: Float = radius,
		turnDegrees: Double = 0.0,
	): Pair<Float, Float> {
		val r = Math.toRadians(angleDegrees)
		val x = radius * cos(r)
		val y = radiusY * sin(r)
		val turn = Math.toRadians(turnDegrees)
		return (centerX + x * cos(turn) - y * sin(turn)).toFloat() to (centerY + x * sin(turn) + y * cos(turn)).toFloat()
	}

	/**
	 * Feeds a single-finger stroke tracing [sweepDegrees] of a circle of [radius] (an ellipse, if
	 * [radiusY] differs, turned by [turnDegrees]), as [nMove] move samples over [durationMs]. If
	 * [secondFingerAfterMove] is set, a second pointer goes down after that many moves (disqualifying the stroke).
	 */
	private fun feedCircle(
		detector: GestureDetectorHelper.CircleGestureDetector,
		radius: Float,
		sweepDegrees: Double,
		nMove: Int = 16,
		durationMs: Long = 500,
		secondFingerAfterMove: Int? = null,
		radiusY: Float = radius,
		turnDegrees: Double = 0.0,
	) {
		detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(pointAt(radius, 0.0, radiusY, turnDegrees))))
		for (i in 0 until nMove) {
			val angle = sweepDegrees * i / (nMove - 1)
			val t = durationMs * (i + 1) / nMove
			val p = pointAt(radius, angle, radiusY, turnDegrees)
			if (secondFingerAfterMove != null && i == secondFingerAfterMove) {
				detector.onTouchEvent(
					event(MotionEvent.ACTION_POINTER_DOWN, 0, t, listOf(p, p.first + 20f to p.second), actionIndex = 1),
				)
			}
			detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, t, listOf(p)))
		}
		detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, durationMs, listOf(pointAt(radius, sweepDegrees, radiusY, turnDegrees))))
	}

	private fun detect(block: (GestureDetectorHelper.CircleGestureDetector) -> Unit): Boolean {
		var detected = false
		block(newDetector { detected = true })
		return detected
	}

	@Test
	fun `a full-width single-finger circle is detected`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0) }).isTrue()
	}

	@Test
	fun `the circle of the gesture injector is detected`() {
		// security/tools/inject-gestures: 80% of the screen wide, 375 degrees, 36 moves in 0.9 s.
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 375.0, nMove = 36, durationMs = 900) }).isTrue()
	}

	@Test
	fun `a sweep just past the threshold is detected`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 335.0) }).isTrue()
	}

	@Test
	fun `a sweep below the threshold is rejected`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 300.0) }).isFalse()
	}

	@Test
	fun `the sweep counts the arc from the touch-down and to the lift-off`() {
		// The moves alone cover 20..320 degrees, 300 in all, below the threshold. The finger went down at
		// 0 and lifted at 340, so the stroke swept 340 degrees.
		val detected =
			detect { detector ->
				detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(pointAt(400f, 0.0))))
				val n = 16
				for (i in 0 until n) {
					val p = pointAt(400f, 20.0 + 300.0 * i / (n - 1))
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 500L * (i + 1) / n, listOf(p)))
				}
				detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 500, listOf(pointAt(400f, 340.0))))
			}
		assertThat(detected).isTrue()
	}

	@Test
	fun `too few points is rejected`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0, nMove = 8) }).isFalse()
	}

	@Test
	fun `too short a stroke is rejected`() {
		assertThat(
			detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0, durationMs = GestureDetectorHelper.MIN_CIRCLE_DURATION_MS - 1) },
		).isFalse()
	}

	@Test
	fun `a circle narrower than the width threshold is rejected`() {
		// radius 100 -> 200px wide, below 0.70 * 1000 = 700px, even though it is a full rotation.
		assertThat(detect { feedCircle(it, radius = 100f, sweepDegrees = 360.0) }).isFalse()
	}

	@Test
	fun `a turn to a narrower screen after the detector was made lowers the width threshold`() {
		// Made 2000px wide (threshold 1400px), then turned to 1000px (700px): an 800px circle counts.
		context.resources.displayMetrics.widthPixels = 2 * screenWidth
		val detected =
			detect {
				context.resources.displayMetrics.widthPixels = screenWidth
				feedCircle(it, radius = 400f, sweepDegrees = 360.0)
			}
		assertThat(detected).isTrue()
	}

	@Test
	fun `a turn to a wider screen after the detector was made raises the width threshold`() {
		// Made 1000px wide (threshold 700px), then turned to 2000px (1400px): an 800px circle is too small.
		val detected =
			detect {
				context.resources.displayMetrics.widthPixels = 2 * screenWidth
				feedCircle(it, radius = 400f, sweepDegrees = 360.0)
			}
		assertThat(detected).isFalse()
	}

	@Test
	fun `a second finger disqualifies the stroke`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0, secondFingerAfterMove = 3) }).isFalse()
	}

	@Test
	fun `a straight full-width drag is rejected`() {
		val detected =
			detect { detector ->
				val y = centerY
				detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(100f to y)))
				val n = 16
				for (i in 0 until n) {
					val x = 100f + (800f * i / (n - 1))
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 500L * (i + 1) / n, listOf(x to y)))
				}
				detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 500, listOf(900f to y)))
			}
		assertThat(detected).isFalse()
	}

	@Test
	fun `a flat swipe out and back, one pixel lower, is rejected`() {
		// Out along y = 700 and back along y = 701 to the start: a full 360 degrees around the centre
		// between the two legs, with every other guard met, but not a circle.
		val detected =
			detect { detector ->
				detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(100f to 700f)))
				val n = 8
				for (i in 0 until n) {
					val x = 100f + 800f * (i + 1) / n
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 250L * (i + 1) / n, listOf(x to 700f)))
				}
				for (i in 0 until n) {
					val x = 900f - 800f * (i + 1) / n
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 250L + 250L * (i + 1) / n, listOf(x to 701f)))
				}
				detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 500, listOf(100f to 700f)))
			}
		assertThat(detected).isFalse()
	}

	@Test
	fun `a loose ellipse half as tall as it is wide is detected`() {
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0, radiusY = 200f) }).isTrue()
	}

	@Test
	fun `an ellipse flatter than the roundness threshold is rejected`() {
		// 800 wide and 240 tall, 0.3 of its width: roundness 0.38, below MIN_CIRCLE_ROUNDNESS (0.48).
		assertThat(detect { feedCircle(it, radius = 400f, sweepDegrees = 360.0, radiusY = 120f) }).isFalse()
	}

	@Test
	fun `a diagonal swipe out and back, one pixel to the side, is rejected`() {
		// Out along y = x + 300.5 and back along y = x + 299.5, either side of the box centre: a square
		// bounding box, 800 px wide, and a full 360 degrees around the centre, but not a circle.
		val detected =
			detect { detector ->
				detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(100f to 400.5f)))
				val n = 8
				for (i in 0 until n) {
					val x = 100f + 800f * (i + 1) / n
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 250L * (i + 1) / n, listOf(x to x + 300.5f)))
				}
				for (i in 0 until n) {
					val x = 900f - 800f * (i + 1) / n
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 250L + 250L * (i + 1) / n, listOf(x to x + 299.5f)))
				}
				detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 500, listOf(100f to 400.5f)))
			}
		assertThat(detected).isFalse()
	}

	@Test
	fun `a half-height ellipse turned 45 degrees is detected`() {
		assertThat(detect { feedCircle(it, radius = 500f, sweepDegrees = 360.0, radiusY = 250f, turnDegrees = 45.0) }).isTrue()
	}

	@Test
	fun `an ellipse flatter than the roundness threshold, turned 45 degrees, is rejected`() {
		// 0.3 as wide across as it is long, like the flat ellipse above, but its bounding box is square.
		assertThat(detect { feedCircle(it, radius = 500f, sweepDegrees = 360.0, radiusY = 150f, turnDegrees = 45.0) }).isFalse()
	}

	@Test
	fun `an ellipse just round enough, turned 45 degrees, is detected`() {
		// 0.42 as wide across as it is long: roundness 0.51, just above MIN_CIRCLE_ROUNDNESS (0.48).
		assertThat(detect { feedCircle(it, radius = 500f, sweepDegrees = 360.0, radiusY = 210f, turnDegrees = 45.0) }).isTrue()
	}

	@Test
	fun `an ellipse just too flat, turned 45 degrees, is rejected`() {
		// 0.35 as wide across as it is long: roundness 0.435, just below MIN_CIRCLE_ROUNDNESS (0.48).
		assertThat(detect { feedCircle(it, radius = 500f, sweepDegrees = 360.0, radiusY = 175f, turnDegrees = 45.0) }).isFalse()
	}

	@Test
	fun `roundness does not depend on how many samples each part of the stroke has`() {
		fun ellipse(angles: List<Double>) = angles.map { pointAt(400f, it, radiusY = 200f).let { (x, y) -> PointF(x, y) } }
		val even = ellipse((0..24).map { 360.0 * it / 24 })
		val uneven = ellipse((0..4).map { 180.0 * it / 4 } + (1..20).map { 180.0 + 180.0 * it / 20 })
		assertThat(GestureDetectorHelper.roundness(uneven)).isWithin(0.01).of(GestureDetectorHelper.roundness(even))
	}

	@Test
	fun `splitting a segment into more samples does not change roundness`() {
		val corners = listOf(100f to 580f, 900f to 580f, 900f to 820f, 100f to 820f, 100f to 580f).map { (x, y) -> PointF(x, y) }
		val split =
			corners.zipWithNext().flatMap { (a, b) ->
				(0 until 10).map { j -> PointF(a.x + (b.x - a.x) * j / 10, a.y + (b.y - a.y) * j / 10) }
			} + corners.last()
		assertThat(GestureDetectorHelper.roundness(corners)).isWithin(1e-9).of(GestureDetectorHelper.roundness(split))
	}

	@Test
	fun `a flat rectangle sampled only near its corners is rejected`() {
		// 800 x 240, 0.3 as tall as it is wide, with every sample within a pixel of a corner: roundness
		// 0.40. Each side weighted at its midpoint instead would score 0.55, a circle.
		val moves =
			listOf(
				899f to 580f,
				900f to 580f,
				900f to 581f,
				900f to 819f,
				900f to 820f,
				899f to 820f,
				101f to 820f,
				100f to 820f,
				100f to 819f,
				100f to 581f,
				100f to 580f,
			)
		val detected =
			detect { detector ->
				detector.onTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(100f to 580f)))
				moves.forEachIndexed { i, p ->
					detector.onTouchEvent(event(MotionEvent.ACTION_MOVE, 0, 500L * (i + 1) / moves.size, listOf(p)))
				}
				detector.onTouchEvent(event(MotionEvent.ACTION_UP, 0, 500, listOf(100f to 580f)))
			}
		assertThat(detected).isFalse()
	}
}
