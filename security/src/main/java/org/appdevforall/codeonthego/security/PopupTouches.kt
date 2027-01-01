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

import android.annotation.SuppressLint
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.PopupWindow

private const val TAG = "PopupTouches"

/**
 * The popup window that shows [rootView], or null when none does. Android keeps it in a private class, so
 * this reads hidden APIs, which IDEApplication unlocks. If a future Android changes them, touches on a
 * popup go unseen, as they did before ADFA-7797.
 */
internal fun popupWindowOf(rootView: View): PopupWindow? =
	runCatching {
		if (!rootView.javaClass.name.startsWith(PopupWindow::class.java.name + '$')) return null
		val owner = rootView.javaClass.declaredFields.firstOrNull { it.type == PopupWindow::class.java } ?: return null
		owner.isAccessible = true
		owner.get(rootView) as? PopupWindow
	}.onFailure { e -> Log.w(TAG, "Failed to find the popup of a window; touches on it go unseen", e) }.getOrNull()

/**
 * Passes every touch on this popup through [filter] on its way to the content and to the popup itself. Call
 * each time the popup is shown, as [rootView] is new each time. The popup also gets every finger ([getEveryFinger]).
 */
internal fun PopupWindow.watchTouches(
	rootView: View,
	filter: (MotionEvent, (MotionEvent) -> Boolean) -> Boolean,
) {
	// Without knowing the popup's own interceptor, setting one could replace it.
	val current =
		touchInterceptor().getOrElse { e ->
			Log.w(TAG, "Failed to read a popup's touch interceptor; touches on it go unseen", e)
			return
		}
	// Replaces the one from an earlier showing: two would count each finger twice.
	setTouchInterceptor(PopupTouches(if (current is PopupTouches) current.own else current, filter))
	// The property for the popup's later updates, the flag for the window about to be added.
	isSplitTouchEnabled = false
	getEveryFinger(rootView)
}

/**
 * Gives the window of [rootView], which is about to be added, every finger of a gesture that starts on it.
 * Android otherwise gives each window the fingers that land on it, so with one finger on the completion list
 * and two on the code beside it, no window sees three. [SecurityController] does the same for a screen.
 * Android 16 ignores this, so [SharedTap] counts the fingers of all windows.
 */
internal fun getEveryFinger(rootView: View) {
	(rootView.layoutParams as? WindowManager.LayoutParams)?.apply {
		flags = flags and WindowManager.LayoutParams.FLAG_SPLIT_TOUCH.inv()
	}
}

/** The interceptor the popup has now: a dropdown list has one of its own, which must still run. */
@SuppressLint("DiscouragedPrivateApi")
private fun PopupWindow.touchInterceptor(): Result<View.OnTouchListener?> =
	runCatching {
		val field = PopupWindow::class.java.getDeclaredField("mTouchInterceptor")
		field.isAccessible = true
		field.get(this) as View.OnTouchListener?
	}

private class PopupTouches(
	val own: View.OnTouchListener?,
	private val filter: (MotionEvent, (MotionEvent) -> Boolean) -> Boolean,
) : View.OnTouchListener {
	private var resending = false

	// False lets the popup go on with this event. One the filter sends in its place, a cancel or a touch it
	// held, has to go through the popup from the start, which calls this again.
	@SuppressLint("ClickableViewAccessibility")
	override fun onTouch(
		view: View,
		event: MotionEvent,
	): Boolean {
		if (resending) return own?.onTouch(view, event) ?: false
		return filter(event) { passed ->
			if (passed === event) return@filter own?.onTouch(view, event) ?: false
			resending = true
			try {
				view.dispatchTouchEvent(passed)
			} finally {
				resending = false
			}
			true
		}
	}
}
