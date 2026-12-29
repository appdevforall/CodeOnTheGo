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
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class NeutralizationMarkerTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun clean() {
		NeutralizationMarker.pipFile(context).delete()
		NeutralizationMarker.pip2File(context).delete()
	}

	@Test
	fun `a fresh install is not wiped`() {
		assertThat(NeutralizationMarker.isWiped(context)).isFalse()
	}

	@Test
	fun `isWiped is true once the pip marker exists`() {
		NeutralizationMarker.pipFile(context).apply { parentFile?.mkdirs() }.createNewFile()
		assertThat(NeutralizationMarker.isWiped(context)).isTrue()
	}

	@Test
	fun `either marker alone is enough`() {
		NeutralizationMarker.pip2File(context).apply { parentFile?.mkdirs() }.createNewFile()
		assertThat(NeutralizationMarker.isWiped(context)).isTrue()
	}

	@Test
	fun `tamper signature - blank prefs + stealth alias in place of the real icon + no marker`() {
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = false,
				hideArmed = false,
				wipeArmed = false,
				stealthAliasEnabled = true,
				realIconEnabled = false,
			),
		).isTrue()
	}

	@Test
	fun `not tamper - a fresh install has no stealth alias enabled`() {
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = false,
				hideArmed = false,
				wipeArmed = false,
				stealthAliasEnabled = false,
				realIconEnabled = true,
			),
		).isFalse()
	}

	@Test
	fun `not tamper - a marker is already present (handled as wiped)`() {
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = true,
				hideArmed = false,
				wipeArmed = false,
				stealthAliasEnabled = true,
				realIconEnabled = false,
			),
		).isFalse()
	}

	@Test
	fun `not tamper - still armed, so prefs are not blank`() {
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = false,
				hideArmed = true,
				wipeArmed = false,
				stealthAliasEnabled = true,
				realIconEnabled = false,
			),
		).isFalse()
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = false,
				hideArmed = false,
				wipeArmed = true,
				stealthAliasEnabled = true,
				realIconEnabled = false,
			),
		).isFalse()
	}

	@Test
	fun `not tamper - the real icon is enabled beside a stealth one`() {
		// What a restore that failed halfway leaves on an install that was never wiped; the user then
		// disarmed both features, so the prefs are blank too.
		assertThat(
			NeutralizationMarker.isTamperSignature(
				wiped = false,
				hideArmed = false,
				wipeArmed = false,
				stealthAliasEnabled = true,
				realIconEnabled = true,
			),
		).isFalse()
	}
}
