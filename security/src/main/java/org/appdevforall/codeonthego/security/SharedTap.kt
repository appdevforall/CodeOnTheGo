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
import java.util.WeakHashMap
import kotlin.math.hypot

/**
 * Sees a three-finger tap whose fingers land on more than one of the app's windows, such as one on the code and
 * two on the completion list. Android gives each window only its own fingers then, so no window sees three. Up
 * to Android 15 a window can ask for them all ([getEveryFinger]), but Android 16 ignores that.
 *
 * The limits are those of [GestureDetectorHelper.ThreeFingerTapDetector]. The tap counts as soon as every finger
 * on one of the windows has lifted: a popup that closes under its fingers never tells that they lifted.
 */
internal class SharedTap(
	private val onTap: () -> Unit,
) {
	private class Fingers {
		val landed = mutableMapOf<Int, PointF>()
		var down = 0
	}

	// Weak: a popup that closes under its fingers tells nothing, and must not keep its screen in memory until the next touch.
	private val windows = WeakHashMap<Any, Fingers>()
	private var startTime = 0L
	private var drift = 0f
	private var hadThree = false

	private val threeDown: Boolean
		get() = windows.size > 1 && windows.values.sumOf { it.down } >= GestureDetectorHelper.REQUIRED_POINTER_COUNT

	/**
	 * Takes [event] of one [window], which is any object that stands for the window. Returns whether three fingers
	 * over more than one window have been down since the first of them landed, tap or not.
	 */
	fun onTouchEvent(
		window: Any,
		context: Context,
		event: MotionEvent,
	): Boolean {
		val action = event.actionMasked
		if (action == MotionEvent.ACTION_DOWN) {
			// Fingers that never lifted are too late for a tap, or were on a popup that closed.
			if (windows.isEmpty() || !inTime(event)) {
				windows.clear()
				startTime = event.eventTime
				drift = 0f
				hadThree = false
			}
			windows[window] = Fingers()
		}
		val fingers = windows[window] ?: return false
		for (i in 0 until event.pointerCount) {
			val now = GestureDetectorHelper.screenPoint(event, i)
			val landed = fingers.landed.getOrPut(event.getPointerId(i)) { now }
			drift = maxOf(drift, hypot(now.x - landed.x, now.y - landed.y))
		}
		fingers.down = event.pointerCount
		val three = threeDown
		hadThree = hadThree || three
		when (action) {
			MotionEvent.ACTION_POINTER_UP -> {
				fingers.landed.remove(event.getPointerId(event.actionIndex))
				fingers.down--
			}

			MotionEvent.ACTION_UP -> {
				end(window, hadThree && inTime(event) && within(GestureDetectorHelper.MAX_TAP_DRIFT_DP, context))
			}

			MotionEvent.ACTION_CANCEL -> {
				end(window, three && inTime(event) && within(GestureDetectorHelper.MAX_TAKEN_TAP_DRIFT_DP, context))
			}
		}
		return hadThree
	}

	private fun inTime(event: MotionEvent) = event.eventTime - startTime <= GestureDetectorHelper.MAX_TAP_DURATION_MS

	private fun within(
		limitDp: Float,
		context: Context,
	) = drift <= limitDp * context.resources.displayMetrics.density

	private fun end(
		window: Any,
		tapped: Boolean,
	) {
		if (!tapped) {
			windows.remove(window)
			return
		}
		// The other windows' fingers still have to lift, and must not count again.
		windows.clear()
		onTap()
	}
}
