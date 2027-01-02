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

/**
 * Hands one window's touches on, keeping the three-finger tap that hides from clicking anything. Android
 * splits a gesture between the views under the fingers, so a finger on a button that lifts before the
 * others would click it, before the tap is complete. Once a third finger lands while the triggers are on,
 * or the hide engages, the window gets one cancel and then nothing until the next gesture. The third
 * finger, not the second: a pinch takes two. One for each window, since a window has its own gesture; the
 * fingers on the app's other windows count too ([SharedTap]).
 *
 * @param triggersOn whether the tap may hide here now.
 * @param watch sees every touch, whatever the window gets.
 */
internal class HideTouchFilter(
	private val context: Context,
	private val triggersOn: () -> Boolean,
	private val watch: (MotionEvent) -> Unit,
) {
	private var withholding = false

	/** Passes [event], or a cancel in its place, to [dispatch]; returns [withheld] for one the window doesn't get. */
	fun <T> pass(
		event: MotionEvent,
		withheld: T,
		dispatch: (MotionEvent) -> T,
	): T {
		watch(event)
		val on = triggersOn()
		val shared = on && InstantHide.sharedTap.onTouchEvent(this, context, event)
		if (event.actionMasked == MotionEvent.ACTION_DOWN) withholding = false
		if (withholding) return withheld
		val tapping = shared || (on && event.pointerCount >= GestureDetectorHelper.REQUIRED_POINTER_COUNT)
		if (!tapping && !InstantHide.isHidden(context)) return dispatch(event)
		withholding = true
		val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
		return try {
			dispatch(cancel)
		} finally {
			cancel.recycle()
		}
	}
}
