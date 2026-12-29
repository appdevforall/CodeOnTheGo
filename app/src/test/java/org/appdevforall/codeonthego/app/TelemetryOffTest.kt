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
import android.content.pm.PackageManager
import android.os.Looper
import android.os.UserManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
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
		// Instant Hide turns on only where the touchscreen can report its three-finger taps.
		shadowOf(RuntimeEnvironment.getApplication().packageManager)
			.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
	}

	@After
	fun tearDown() {
		SecurityPreferences.instantHideEnabled = false
		SecurityPreferences.instantWipeEnabled = false
	}

	// Turning Instant Hide on opens its rehearsal, which needs a screen to start from and to answer.
	private fun screen(): ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

	@Test
	fun `turning Instant Hide on in Settings, once rehearsed, records telemetry as declined`() {
		val screen = screen()

		InstantHidePreference().onCreateView(screen).callChangeListener(true)
		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.GRANTED)
		shadowOf(screen).receiveResult(shadowOf(screen).nextStartedActivityForResult.intent, Activity.RESULT_OK, null)

		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.DECLINED)
	}

	@Test
	fun `turning Instant Hide off leaves telemetry as it was`() {
		val preference = InstantHidePreference().onCreateView(screen())

		preference.callChangeListener(false)

		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.GRANTED)
	}

	private val started: AtomicBoolean
		get() =
			DeviceProtectedApplicationLoader::class.java
				.getDeclaredField("telemetryInitialized")
				.apply { isAccessible = true }
				.get(DeviceProtectedApplicationLoader) as AtomicBoolean

	/**
	 * Starts telemetry off the main thread, as the app does: a start that goes on waits for the main looper,
	 * which this test holds. What the start threw goes to [failure].
	 */
	private fun startTelemetry(failure: AtomicReference<Throwable?>): Thread =
		thread(isDaemon = true) {
			try {
				runBlocking { DeviceProtectedApplicationLoader.initTelemetryIfConsented(mockk(relaxed = true)) }
			} catch (t: Throwable) {
				failure.set(t)
			}
		}

	@Test
	fun `telemetry does not start while Instant Hide is on, though consent says yes`() {
		SecurityPreferences.instantHideEnabled = true
		started.set(false)
		val failure = AtomicReference<Throwable?>()

		val worker = startTelemetry(failure)
		worker.join(5_000)

		// Ended, and without throwing: else it never reached the check this test is for.
		assertThat(worker.isAlive).isFalse()
		failure.get()?.let { throw it }
		assertThat(started.get()).isFalse()
	}

	@Test
	fun `Instant Hide turned on while Sentry starts turns telemetry off before analytics starts`() {
		SecurityPreferences.instantHideEnabled = false
		started.set(false)
		val failure = AtomicReference<Throwable?>()
		val main = shadowOf(Looper.getMainLooper())

		val worker = startTelemetry(failure)
		// Past the first check, Sentry started, and waiting for the main thread to start analytics.
		val deadline = System.currentTimeMillis() + 10_000
		while (main.isIdle && worker.isAlive && System.currentTimeMillis() < deadline) Thread.sleep(10)
		assertThat(main.isIdle).isFalse()

		// The Settings switch, on the main thread.
		SecurityPreferences.instantHideEnabled = true
		TelemetryOff.apply()
		// Analytics starts by observing the app's lifecycle.
		val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
		lifecycle.removeObserver(DeviceProtectedApplicationLoader)
		val observers = lifecycle.observerCount
		main.idle()
		worker.join(5_000)

		assertThat(worker.isAlive).isFalse()
		// A start that threw adds no observer either; it would pass the check below without the fix.
		failure.get()?.let { throw it }
		assertThat(lifecycle.observerCount).isEqualTo(observers)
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

	private fun unlocked(value: Boolean) {
		shadowOf(RuntimeEnvironment.getApplication().getSystemService(UserManager::class.java)).setUserUnlocked(value)
		if (!value) SecurityPreferences.forgetUnlock()
	}

	@Test
	fun `before the first unlock telemetry counts as off, whatever the settings say`() {
		SecurityPreferences.instantHideEnabled = false
		unlocked(false)
		try {
			assertThat(TelemetryOff.required).isTrue()
		} finally {
			unlocked(true)
		}
	}

	@Test
	fun `once the settings can be read, telemetry starts if Instant Hide is off`() {
		SecurityPreferences.instantHideEnabled = false
		var started = false

		runBlocking { TelemetryOff.whenReadable { started = true } }

		assertThat(started).isTrue()
		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.GRANTED)
	}

	@Test
	fun `once the settings can be read, Instant Hide turns telemetry off instead of starting it`() {
		SecurityPreferences.instantHideEnabled = true
		var started = false

		runBlocking { TelemetryOff.whenReadable { started = true } }

		assertThat(started).isFalse()
		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.DECLINED)
	}

	@Test
	fun `once the settings can be read, Instant Wipe turns telemetry off instead of starting it`() {
		SecurityPreferences.instantHideEnabled = false
		SecurityPreferences.instantWipeEnabled = true
		var started = false

		runBlocking { TelemetryOff.whenReadable { started = true } }

		assertThat(started).isFalse()
		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.DECLINED)
	}
}
