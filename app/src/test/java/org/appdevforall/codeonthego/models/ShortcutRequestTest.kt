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

package org.appdevforall.codeonthego.models

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ShortcutRequestTest {
	@Test
	fun `create project action`() {
		assertThat(ShortcutRequest.parse("org.appdevforall.codeonthego.shortcut.CREATE_PROJECT"))
			.isEqualTo(ShortcutRequest.CreateProject)
	}

	@Test
	fun `open project action`() {
		assertThat(ShortcutRequest.parse("org.appdevforall.codeonthego.shortcut.OPEN_PROJECT"))
			.isEqualTo(ShortcutRequest.OpenProjectList)
	}

	@Test
	fun `an action this app did not define is ignored`() {
		assertThat(ShortcutRequest.parse("android.intent.action.VIEW")).isNull()
		assertThat(ShortcutRequest.parse("org.appdevforall.codeonthego.shortcut.create_project")).isNull()
		assertThat(ShortcutRequest.parse("")).isNull()
	}

	@Test
	fun `no action is ignored`() {
		assertThat(ShortcutRequest.parse(null)).isNull()
	}

	@Test
	fun `open recent needs a location`() {
		assertThat(ShortcutRequest.parse(ShortcutRequest.ACTION_OPEN_RECENT, "/sdcard/CodeOnTheGoProjects/App"))
			.isEqualTo(ShortcutRequest.OpenRecent("/sdcard/CodeOnTheGoProjects/App"))
		assertThat(ShortcutRequest.parse(ShortcutRequest.ACTION_OPEN_RECENT, null)).isNull()
		assertThat(ShortcutRequest.parse(ShortcutRequest.ACTION_OPEN_RECENT, "  ")).isNull()
	}

	@Test
	fun `a location without the open recent action is ignored`() {
		assertThat(ShortcutRequest.parse("android.intent.action.VIEW", "/sdcard/App")).isNull()
		assertThat(ShortcutRequest.parse(ShortcutRequest.ACTION_CREATE_PROJECT, "/sdcard/App"))
			.isEqualTo(ShortcutRequest.CreateProject)
	}

	@Test
	fun `a hand-off replayed from Recents is ignored`() {
		val handOff = Intent().putExtra(ShortcutRequest.EXTRA_KEY, ShortcutRequest.OpenRecent("/sdcard/App"))
		assertThat(
			ShortcutRequest.from(ApplicationProvider.getApplicationContext(), handOff),
		).isEqualTo(ShortcutRequest.OpenRecent("/sdcard/App"))

		handOff.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
		assertThat(ShortcutRequest.from(ApplicationProvider.getApplicationContext(), handOff)).isNull()
	}
}
