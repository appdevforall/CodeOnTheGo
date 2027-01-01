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
import android.os.Build
import android.view.ViewConfiguration
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsCompat.Type

/** How this phone goes back, for the picture on a page that sends the user to the phone's settings (ADFA-6510). */
internal object BackButton {
	// A bar of buttons is 48 dp; the line that a phone with gestures shows is less than half of that.
	private const val MIN_BUTTONS_DP = 40

	// Seen on an OPPO CPH2471 and on Samsung phones; the others' is from pictures of their phones. A user can change it, and no
	// API tells, so the page shows what the button looks like too.
	private val backOnTheRight = setOf("oppo", "realme", "vivo", "iqoo", "xiaomi", "redmi", "poco", "samsung")

	/** Whether Back is the last button of the bar, as some makers have it, and not the first. */
	val isOnTheRight: Boolean get() = Build.BRAND.orEmpty().lowercase() in backOnTheRight

	/** Whether the user goes back by a swipe from the edge: [insets] show no bar that is big enough for buttons. */
	fun isSwipe(
		context: Context,
		insets: WindowInsetsCompat?,
	): Boolean {
		val bar = insets?.getInsetsIgnoringVisibility(Type.navigationBars()) ?: return false
		val buttons = MIN_BUTTONS_DP * context.resources.displayMetrics.density
		return maxOf(bar.left, bar.right, bar.bottom) < buttons && !ViewConfiguration.get(context).hasPermanentMenuKey()
	}
}
