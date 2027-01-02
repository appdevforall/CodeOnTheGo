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

import android.view.MotionEvent
import android.view.View

/**
 * Keeps a gesture that starts outside a dialog or a popup from closing it before the gesture is over. Android
 * closes a popup, and Android 9 a dialog too, as the first finger lands outside it: before a three-finger
 * tap's other fingers land, or a wipe circle is drawn. While [holds] says so, such a touch waits for the last
 * finger to lift, which is when Android 10+ closes a dialog.
 *
 * @param consumed what to answer for a touch that waits.
 */
internal class HeldTouch<T>(
	private val consumed: T,
	private val holds: () -> Boolean,
) {
	private var down: MotionEvent? = null

	/** Passes [event], on the window of [rootView], to [dispatch], or keeps it. */
	fun pass(
		rootView: View,
		event: MotionEvent,
		dispatch: (MotionEvent) -> T,
	): T {
		if (event.actionMasked == MotionEvent.ACTION_DOWN) {
			down = if (isOutside(rootView, event) && holds()) MotionEvent.obtain(event) else null
		}
		val held = down ?: return dispatch(event)
		// A cancel ends here too: the window never got the touch it would cancel.
		if (event.actionMasked != MotionEvent.ACTION_UP) return consumed
		down = null
		dispatch(held)
		return dispatch(event)
	}

	private fun isOutside(
		rootView: View,
		event: MotionEvent,
	): Boolean = !(event.x >= 0 && event.x < rootView.width && event.y >= 0 && event.y < rootView.height)
}
