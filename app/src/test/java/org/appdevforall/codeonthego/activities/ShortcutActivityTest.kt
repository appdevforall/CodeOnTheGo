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

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Rule 1 of the entry point (ADFA-3010): before setup is complete, a shortcut sends the user to
 * [LauncherActivity] and never reaches [MainActivity]. A Robolectric device has no JDK installed, so
 * setup is always incomplete here; the rules that apply after setup are covered by
 * ShortcutRequestTest and by the device checks.
 */
@RunWith(RobolectricTestRunner::class)
class ShortcutActivityTest {
	@Test
	fun `before setup, a shortcut goes to Splash and not to MainActivity`() {
		val intent = Intent(ShortcutRequest.ACTION_CREATE_PROJECT)
		assertThat(runBlocking { ApplicationProvider.getApplicationContext<Context>().isIdeSetupComplete() }).isFalse()
		val controller = Robolectric.buildActivity(ShortcutActivity::class.java, intent).create()
		controller.get().awaitFinish()

		val started = shadowOf(controller.get()).nextStartedActivity
		assertThat(started.component?.className).isEqualTo(LauncherActivity::class.java.name)
		assertThat(started.hasExtra(ShortcutRequest.EXTRA_KEY)).isFalse()
		assertThat(shadowOf(controller.get()).nextStartedActivity).isNull()
		assertThat(controller.get().isFinishing).isTrue()
	}

	@Test
	fun `MainActivity hand-off moves it to the front without finishing the screens above it`() {
		val flags = shortcutHandOffFlags(toEditor = false)
		assertThat(flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).isNotEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_SINGLE_TOP).isNotEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
	}

	@Test
	fun `editor hand-off never clears the top, to protect unsaved work`() {
		val flags = shortcutHandOffFlags(toEditor = true)
		assertThat(flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).isEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_SINGLE_TOP).isNotEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
	}
}
