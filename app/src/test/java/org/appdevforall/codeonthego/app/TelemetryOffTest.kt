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

package org.appdevforall.codeonthego.app

import android.app.Activity
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.appdevforall.codeonthego.preferences.InstantHide as InstantHidePreference

// BaseApplication, not the IDE's: its start-up runs on in the background, and with telemetry consented
// it crashes there in a test, through a handler each earlier IDE application chained.
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class TelemetryOffTest {
	@Before
	fun setUp() {
		System.setProperty("androidide.test.mode", "true")
		StatPreferences.telemetryConsent = TelemetryConsent.GRANTED
	}

	@After
	fun tearDown() {
		SecurityPreferences.instantHideEnabled = false
		SecurityPreferences.instantWipeEnabled = false
	}

	// Turning Instant Hide on opens the practice screen, which needs a screen to start from.
	private fun screen(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

	@Test
	fun `turning Instant Hide on in Settings records telemetry as declined`() {
		val preference = InstantHidePreference().onCreateView(screen())

		preference.callChangeListener(true)

		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.DECLINED)
	}

	@Test
	fun `turning Instant Hide off leaves telemetry as it was`() {
		val preference = InstantHidePreference().onCreateView(screen())

		preference.callChangeListener(false)

		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.GRANTED)
	}

	@Test
	fun `telemetry must stay off exactly while Instant Hide is on`() {
		SecurityPreferences.instantHideEnabled = false
		assertThat(TelemetryOff.required).isFalse()

		SecurityPreferences.instantHideEnabled = true
		assertThat(TelemetryOff.required).isTrue()
	}

	@Test
	fun `telemetry must stay off while Instant Wipe is on, too`() {
		SecurityPreferences.instantHideEnabled = false
		SecurityPreferences.instantWipeEnabled = true

		assertThat(TelemetryOff.required).isTrue()
	}
}
