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

package org.appdevforall.codeonthego.activities

import android.app.Activity
import android.os.Looper
import com.google.common.truth.Truth.assertWithMessage
import org.robolectric.Shadows.shadowOf

/** Runs the main looper until this activity finishes: the entry points check the setup on another thread. */
internal fun Activity.awaitFinish() {
	val deadline = System.currentTimeMillis() + 5_000
	while (!isFinishing && System.currentTimeMillis() < deadline) {
		shadowOf(Looper.getMainLooper()).idle()
		Thread.sleep(10)
	}
	assertWithMessage("the activity finishes").that(isFinishing).isTrue()
}
