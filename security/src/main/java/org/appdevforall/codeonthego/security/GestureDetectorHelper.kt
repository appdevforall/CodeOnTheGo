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
import android.content.pm.PackageManager
import android.graphics.PointF
import android.os.Build
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Touch-gesture detectors for the "Instant Hide" security feature (ADFA-40): a single, eyes-free
 * gesture that disguises the IDE, and a deliberate counter-gesture that exits the disguise.
 *
 * Timing is read from [MotionEvent.getDownTime] / [MotionEvent.getEventTime] rather than the wall
 * clock, so a gesture's duration is the input system's own measurement (and so the detectors are
 * deterministically testable from synthesised events).
 *
 * [CircleGestureDetector] drives Instant Wipe (ADFA-6510): a deliberate single-finger circular sweep,
 * shaped to be hard to perform by accident while scrolling an editor or the terminal.
 */
object GestureDetectorHelper {
	// Three-finger tap (enter disguise).
	const val REQUIRED_POINTER_COUNT = 3
	const val MAX_TAP_DURATION_MS = 600L
	const val MAX_TAP_DRIFT_DP = 50f

	// A tap that the phone takes away: Android's own touch slop. An itel A667L waits for its three-finger
	// screenshot swipe and takes the touch 10 dp into it, which is no tap.
	const val MAX_TAKEN_TAP_DRIFT_DP = 8f

	// Slow double three-finger tap (exit disguise): the gap between the two taps.
	const val MIN_DOUBLE_TAP_GAP_MS = 150L
	const val MAX_DOUBLE_TAP_GAP_MS = 1600L

	// Single-finger circular sweep (Instant Wipe). A near-full rotation spanning most of the screen
	// width: deliberately awkward so an editor/terminal scroll or a scribble cannot accumulate it.
	const val MIN_STROKE_POINTS = 10
	const val MIN_CIRCLE_DURATION_MS = 400L
	const val MIN_CIRCLE_WIDTH_FRACTION = 0.70f

	// A circle is round: a swipe out and back along nearly the same line, in any direction, also turns a
	// full 360 degrees around the centre between its two legs. So the stroke's roundness must be at
	// least this. An ellipse about 0.39 as wide across as it is long scores 0.48; a straight stroke 0.
	const val MIN_CIRCLE_ROUNDNESS = 0.48
	const val MIN_CIRCLE_SWEEP_DEGREES = 330.0

	// A circle leaves its middle empty; a wandering stroke crosses it. At most this share of the path may run
	// through the inner half: room for a finger that lands inside the circle and moves out to it.
	const val MAX_CIRCLE_INSIDE_SHARE = 0.10

	// A circle heads every way in turn, a pan along two lines at right angles: 0 for a circle, 1 for a
	// rectangle. CircleGestureRatesTest measures both limits, on circles as on pans.
	const val MAX_CIRCLE_SQUARENESS = 0.60

	/**
	 * How round a stroke is, whatever its direction: 0 for a straight line, 1 for a circle. It is the
	 * square root of the smaller principal second moment of the path over the larger, that is the
	 * stroke's spread across its main axis over its spread along it. The moments are those of the path
	 * itself, each segment integrated along its length, so splitting a segment into more samples does
	 * not change the result, wherever along the stroke the samples fall.
	 */
	internal fun roundness(points: List<PointF>): Double {
		// Segment i runs from points[i] to points[i + 1].
		val segments = points.size - 1
		if (segments < 1) return 0.0
		val length =
			DoubleArray(segments) { i ->
				hypot((points[i + 1].x - points[i].x).toDouble(), (points[i + 1].y - points[i].y).toDouble())
			}
		val total = length.sum()
		if (total == 0.0) return 0.0
		val meanX = (0 until segments).sumOf { length[it] * (points[it].x + points[it + 1].x) / 2.0 } / total
		val meanY = (0 until segments).sumOf { length[it] * (points[it].y + points[it + 1].y) / 2.0 } / total
		var xx = 0.0
		var yy = 0.0
		var xy = 0.0
		for (i in 0 until segments) {
			// The segment's ends, about the mean. A point moving evenly from a to b gives, integrated over
			// the segment, length * (ax * ax + ax * bx + bx * bx) / 3 for x * x, and likewise for the others.
			val ax = points[i].x - meanX
			val ay = points[i].y - meanY
			val bx = points[i + 1].x - meanX
			val by = points[i + 1].y - meanY
			xx += length[i] * (ax * ax + ax * bx + bx * bx) / 3
			yy += length[i] * (ay * ay + ay * by + by * by) / 3
			xy += length[i] * (2 * ax * ay + 2 * bx * by + ax * by + bx * ay) / 6
		}
		val mean = (xx + yy) / 2
		val spread = hypot((xx - yy) / 2, xy)
		val major = mean + spread
		val minor = mean - spread
		return if (major <= 0.0) 0.0 else sqrt(maxOf(minor, 0.0) / major)
	}

	/**
	 * The share of the stroke's length inside the ellipse half as wide and half as tall as its bounding
	 * box, about the same centre. Each segment is measured at ten places, so a fast crossing with no sample
	 * in the middle counts too.
	 */
	internal fun insideShare(points: List<PointF>): Double {
		val centerX = (points.minOf { it.x } + points.maxOf { it.x }) / 2.0
		val centerY = (points.minOf { it.y } + points.maxOf { it.y }) / 2.0
		val halfWidth = points.maxOf { it.x } - centerX
		val halfHeight = points.maxOf { it.y } - centerY
		var inside = 0.0
		var total = 0.0
		points.zipWithNext { a, b ->
			val step = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()) / 10
			for (i in 0 until 10) {
				val at = (i + 0.5) / 10
				val x = a.x + (b.x - a.x) * at
				val y = a.y + (b.y - a.y) * at
				if (hypot((x - centerX) / halfWidth, (y - centerY) / halfHeight) < 0.5) inside += step
				total += step
			}
		}
		return inside / total
	}

	/**
	 * How much the stroke runs along two directions at right angles, whatever those are: 1 for a rectangle
	 * or any pan of straight right-angled legs, however long, 0 for a circle of any number of turns. It is
	 * the mean direction with each angle taken four times, so that all four sides of a rectangle agree.
	 * Directions are read over a tenth of the stroke's width, as a shaking finger's change at every sample.
	 */
	internal fun squareness(points: List<PointF>): Double {
		val stride = (points.maxOf { it.x } - points.minOf { it.x }) / 10
		var from = points.first()
		var cosSum = 0.0
		var sinSum = 0.0
		var total = 0.0
		for (to in points) {
			val dx = (to.x - from.x).toDouble()
			val dy = (to.y - from.y).toDouble()
			val length = hypot(dx, dy)
			if (length < stride || length == 0.0) continue
			val angle = 4 * atan2(dy, dx)
			cosSum += length * cos(angle)
			sinSum += length * sin(angle)
			total += length
			from = to
		}
		return hypot(cosSum, sinSum) / total
	}

	/** An IDE window has seen three fingers at once, so this touchscreen can report the taps whatever it declares. */
	internal var threeFingersSeen = false

	/**
	 * Whether the touchscreen can report the three-finger taps, the exit's among them. Android has no feature
	 * for three points: this one means five or more, so a screen without it counts once three fingers were seen.
	 */
	fun canReportThreeFingers(context: Context): Boolean =
		threeFingersSeen || context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND)

	/**
	 * Whether a screen reader such as TalkBack explores by touch: it handles touches itself, so the app may
	 * not see the gestures here.
	 */
	fun isTouchExplorationOn(context: Context): Boolean =
		context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

	/**
	 * Fires [onDetected] with the time a single three-finger tap ended, when it completes within
	 * [MAX_TAP_DURATION_MS] and with no pointer drifting more than [MAX_TAP_DRIFT_DP].
	 *
	 * A phone with three-finger gestures of its own, such as a screenshot swipe, can take the touch away as
	 * the third finger lands: the app gets a cancel and never sees the fingers lift. So a cancel ends a tap
	 * too, while all three fingers are still down within [MAX_TAKEN_TAP_DRIFT_DP] of where they landed. The
	 * app can't tell such a tap from the start of the phone's gesture, so that counts too, and so does a palm
	 * that the phone rejects while three parts of it rest there. A cancel after a finger has moved farther
	 * does not count, nor one with fewer fingers.
	 */
	class ThreeFingerTapDetector(
		private val context: Context,
		private val onDetected: (upEventTime: Long) -> Unit,
	) {
		private var maxPointerCount = 0
		private val initialPositions = mutableMapOf<Int, PointF>()
		private var driftExceeded = false

		// One touch is one tap, whatever a phone that rewrites the events sends after the one that counted.
		private var counted = false

		/** Whether the last tap ended in a cancel: this phone takes the touch away for a gesture of its own. */
		var taken = false
			private set

		fun onTouchEvent(event: MotionEvent): Boolean {
			when (event.actionMasked) {
				MotionEvent.ACTION_DOWN -> {
					maxPointerCount = 1
					driftExceeded = false
					counted = false
					initialPositions.clear()
					initialPositions[event.getPointerId(0)] = screenPoint(event, 0)
				}

				MotionEvent.ACTION_POINTER_DOWN -> {
					maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
					val idx = event.actionIndex
					initialPositions[event.getPointerId(idx)] = screenPoint(event, idx)
				}

				MotionEvent.ACTION_MOVE -> {
					if (hasDrifted(event, MAX_TAP_DRIFT_DP)) driftExceeded = true
				}

				MotionEvent.ACTION_POINTER_UP -> {
					maxPointerCount = maxOf(maxPointerCount, event.pointerCount)
				}

				MotionEvent.ACTION_UP -> {
					if (maxPointerCount >= REQUIRED_POINTER_COUNT) return end(event)
				}

				// Its own count and positions: Android drops the moves that waited behind a cancel, and a phone
				// can turn the third finger's landing itself into the cancel.
				MotionEvent.ACTION_CANCEL -> {
					if (event.pointerCount >= REQUIRED_POINTER_COUNT && !hasDrifted(event, MAX_TAKEN_TAP_DRIFT_DP)) {
						return end(event)
					}
				}
			}
			return false
		}

		private fun end(event: MotionEvent): Boolean {
			if (counted || driftExceeded || event.eventTime - event.downTime > MAX_TAP_DURATION_MS) return false
			counted = true
			taken = event.actionMasked == MotionEvent.ACTION_CANCEL
			onDetected(event.eventTime)
			return true
		}

		/** Whether a finger in [event] is more than [limitDp] from where it landed. */
		private fun hasDrifted(
			event: MotionEvent,
			limitDp: Float,
		): Boolean {
			// Read on use: an activity that handles a display size change itself keeps this detector across it.
			val limitPx = limitDp * context.resources.displayMetrics.density
			return (0 until event.pointerCount).any { i ->
				val landed = initialPositions[event.getPointerId(i)] ?: return@any false
				val now = screenPoint(event, i)
				hypot(now.x - landed.x, now.y - landed.y) > limitPx
			}
		}

		/**
		 * Where a finger is on the screen, not in the view: up to Android 15, ViewGroup shifts every event into
		 * the child's coordinates but a cancel. The rehearsal's view is below a title bar. Android 9 tells the
		 * first finger's place only. Its distance from the view's holds for the others while the window is not
		 * scaled, as a phone's own small floating window is.
		 */
		private fun screenPoint(
			event: MotionEvent,
			index: Int,
		) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			PointF(event.getRawX(index), event.getRawY(index))
		} else {
			PointF(event.getX(index) + event.rawX - event.x, event.getY(index) + event.rawY - event.y)
		}
	}

	/**
	 * Fires [onDetected] on two consecutive three-finger taps whose ends are separated by a
	 * deliberate gap in [[MIN_DOUBLE_TAP_GAP_MS], [MAX_DOUBLE_TAP_GAP_MS]]. A tap outside that window
	 * becomes the new first tap rather than being discarded, so a mistimed attempt can be retried.
	 */
	class SlowDoubleThreeFingerTapDetector(
		context: Context,
		private val onDetected: () -> Unit,
	) {
		private var firstTapUpTime = 0L
		private val singleDetector =
			ThreeFingerTapDetector(context) { upEventTime ->
				if (firstTapUpTime > 0L) {
					val gap = upEventTime - firstTapUpTime
					if (gap in MIN_DOUBLE_TAP_GAP_MS..MAX_DOUBLE_TAP_GAP_MS) {
						firstTapUpTime = 0L
						onDetected()
						return@ThreeFingerTapDetector
					}
				}
				firstTapUpTime = upEventTime
			}

		fun onTouchEvent(event: MotionEvent): Boolean = singleDetector.onTouchEvent(event)
	}

	/**
	 * Fires [onDetected] when a single-finger stroke traces a near-complete circle: one pointer for
	 * the whole stroke, at least [MIN_STROKE_POINTS] move samples lasting at least
	 * [MIN_CIRCLE_DURATION_MS], a bounding box at least [MIN_CIRCLE_WIDTH_FRACTION] of the screen wide,
	 * a [roundness] of at least [MIN_CIRCLE_ROUNDNESS] in whatever direction, an [insideShare] of at most
	 * [MAX_CIRCLE_INSIDE_SHARE], a [squareness] of at most [MAX_CIRCLE_SQUARENESS], and a cumulative signed
	 * sweep around the box centre of at least [MIN_CIRCLE_SWEEP_DEGREES]. A second pointer disqualifies the
	 * stroke, so it never collides with the tap gestures.
	 *
	 * Going on past a full turn is no fault, and neither is ending far from the start for that reason: the
	 * circle fires only as the finger lifts, so a user who sees nothing happen may go round again.
	 */
	class CircleGestureDetector(
		private val context: Context,
		private val onDetected: () -> Unit,
	) {
		// Read on use: an activity that handles rotation itself keeps this detector across it, and a width
		// from before the turn would make the circle impossible or let a much smaller one through.
		private val screenWidthPx: Int get() = context.resources.displayMetrics.widthPixels

		// The stroke's path: the DOWN point, every MOVE sample, and the UP point.
		private val points = mutableListOf<PointF>()
		private var moves = 0
		private var singleFinger = true

		fun onTouchEvent(event: MotionEvent): Boolean {
			when (event.actionMasked) {
				MotionEvent.ACTION_DOWN -> {
					points.clear()
					points.add(PointF(event.x, event.y))
					moves = 0
					singleFinger = true
				}

				// A second finger means this is one of the tap gestures, not a wipe circle.
				MotionEvent.ACTION_POINTER_DOWN -> {
					singleFinger = false
				}

				MotionEvent.ACTION_MOVE -> {
					if (singleFinger) {
						points.add(PointF(event.getX(0), event.getY(0)))
						moves++
					}
				}

				MotionEvent.ACTION_UP -> {
					val duration = event.eventTime - event.downTime
					if (singleFinger) points.add(PointF(event.x, event.y))
					if (singleFinger &&
						moves >= MIN_STROKE_POINTS &&
						duration >= MIN_CIRCLE_DURATION_MS &&
						isCircle()
					) {
						onDetected()
						return true
					}
				}

				MotionEvent.ACTION_CANCEL -> {
					points.clear()
					moves = 0
				}
			}
			return false
		}

		/**
		 * True when the stroke spans enough width, is round enough, keeps out of its middle, is not made of
		 * right-angled legs, and sweeps a near-full turn around its bounding-box centre. Each step's angle delta
		 * is normalised to [-PI, PI] so the running sum measures *net* rotation -- a back-and-forth scribble
		 * cancels out instead of accumulating arc length.
		 */
		private fun isCircle(): Boolean {
			val minX = points.minOf { it.x }
			val maxX = points.maxOf { it.x }
			val minY = points.minOf { it.y }
			val maxY = points.maxOf { it.y }
			val width = maxX - minX
			if (width < screenWidthPx * MIN_CIRCLE_WIDTH_FRACTION) return false
			// Written so that a NaN fails too.
			if (!(roundness(points) >= MIN_CIRCLE_ROUNDNESS)) return false
			if (!(insideShare(points) <= MAX_CIRCLE_INSIDE_SHARE)) return false
			if (!(squareness(points) <= MAX_CIRCLE_SQUARENESS)) return false

			val centerX = (minX + maxX) / 2f
			val centerY = (minY + maxY) / 2f
			var sweep = 0.0
			for (i in 1 until points.size) {
				val a1 = atan2((points[i - 1].y - centerY).toDouble(), (points[i - 1].x - centerX).toDouble())
				val a2 = atan2((points[i].y - centerY).toDouble(), (points[i].x - centerX).toDouble())
				var delta = a2 - a1
				while (delta > Math.PI) delta -= 2 * Math.PI
				while (delta < -Math.PI) delta += 2 * Math.PI
				sweep += delta
			}
			return abs(Math.toDegrees(sweep)) >= MIN_CIRCLE_SWEEP_DEGREES
		}
	}
}
