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
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.CryptogramActivity
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * ADFA-7375: while Instant Hide conceals the IDE, a leftover launcher shortcut shows the disguise and
 * nothing else, and no screen acts on a shortcut request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ShortcutWhileConcealedTest.TestApp::class)
class ShortcutWhileConcealedTest {
	open class TestApp : BaseApplication()

	private val context: Context get() = ApplicationProvider.getApplicationContext()

	@Before
	fun setUp() {
		SecurityPreferences.isHiddenStateActive = false
	}

	@After
	fun tearDown() {
		SecurityPreferences.isHiddenStateActive = false
		NeutralizationMarker.pipFile(context).delete()
	}

	private fun requestIntent() = Intent().putExtra(ShortcutRequest.EXTRA_KEY, ShortcutRequest.OpenRecent("/p/secret") as ShortcutRequest)

	@Test
	fun `while hidden, the shortcut entry point shows the disguise and hands nothing on`() {
		SecurityPreferences.isHiddenStateActive = true
		val intent = Intent(ShortcutRequest.ACTION_OPEN_RECENT).putExtra(ShortcutRequest.EXTRA_LOCATION, "/p/secret")
		val controller = Robolectric.buildActivity(ShortcutActivity::class.java, intent).create()

		val started = shadowOf(controller.get()).nextStartedActivity
		assertThat(started.component?.className).isEqualTo(CryptogramActivity::class.java.name)
		assertThat(started.hasExtra(ShortcutRequest.EXTRA_KEY)).isFalse()
		assertThat(shadowOf(controller.get()).nextStartedActivity).isNull()
		assertThat(controller.get().isFinishing).isTrue()
	}

	@Test
	fun `after a wipe, the shortcut entry point shows the disguise even with the hidden flag clear`() {
		NeutralizationMarker.pipFile(context).apply { parentFile?.mkdirs() }.createNewFile()
		val intent = Intent(ShortcutRequest.ACTION_CREATE_PROJECT)
		val controller = Robolectric.buildActivity(ShortcutActivity::class.java, intent).create()

		assertThat(shadowOf(controller.get()).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
		assertThat(shadowOf(controller.get()).nextStartedActivity).isNull()
		assertThat(ShortcutRequest.from(context, requestIntent())).isNull()
	}

	@Test
	fun `while hidden, a screen reads no shortcut request`() {
		SecurityPreferences.isHiddenStateActive = true
		assertThat(ShortcutRequest.from(context, requestIntent())).isNull()
	}

	@Test
	fun `in the normal state, a screen reads the shortcut request`() {
		assertThat(ShortcutRequest.from(context, requestIntent())).isEqualTo(ShortcutRequest.OpenRecent("/p/secret"))
	}
}
