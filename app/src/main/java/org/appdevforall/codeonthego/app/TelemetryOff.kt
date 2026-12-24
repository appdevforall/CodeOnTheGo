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

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.preference.PreferenceManager
import com.google.firebase.analytics.ktx.analytics
import com.google.firebase.ktx.Firebase
import io.sentry.Sentry
import org.appdevforall.codeonthego.documentation.OffDeviceRequests
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent

/**
 * Turns telemetry off for a user who turns on Instant Hide (ADFA-40): they may be in danger, and Sentry
 * (to GlitchTip) and Firebase Analytics send the device's identity and what the IDE did. The answer is
 * recorded as declined where the IDE reads it before the phone is unlocked, so neither starts again; the
 * help pages go offline, as for any decline. Nothing turns it back on: consent is asked only at setup.
 */
object TelemetryOff {
	private const val TAG = "TelemetryOff"

	/**
	 * Whether a feature that turns telemetry off is on. One that can't be read counts as on, and so does
	 * every one before the first unlock after a boot, when the settings can't be read and would read off.
	 */
	val required: Boolean
		get() =
			runCatching {
				val app = BaseApplication.baseInstance
				// Read afresh: a process started before the unlock keeps the blank settings it found then.
				val settings = if (app.isUserUnlocked) PreferenceManager.getDefaultSharedPreferences(app) else null
				settings?.getBoolean(SecurityPreferences.INSTANT_HIDE, false) ?: true
			}.getOrDefault(true)

	/**
	 * Once the settings can be read, after the first unlock: turns telemetry off if a feature asks, or else
	 * [start]s it, which a process started before the unlock held off until now.
	 */
	suspend fun whenReadable(start: suspend () -> Unit) {
		if (required) apply() else start()
	}

	/**
	 * Each step on its own, so one that fails does not keep the rest from running. A failure goes to logcat
	 * only, through android.util.Log: an SLF4J line could reach a crash report (security/README.md).
	 */
	fun apply() {
		runCatching { StatPreferences.telemetryConsent = TelemetryConsent.DECLINED }
			.onFailure { Log.w(TAG, "Failed to record telemetry as declined", it) }
		runCatching { Sentry.close() }.onFailure { Log.w(TAG, "Failed to stop crash reporting", it) }
		// Firebase keeps its own "collection on" setting from the consent, and starts on its own.
		runCatching { Firebase.analytics.setAnalyticsCollectionEnabled(false) }
			.onFailure { Log.w(TAG, "Failed to stop analytics", it) }
		runCatching { Handler(Looper.getMainLooper()).post { OffDeviceRequests.setOffline(true) } }
			.onFailure { Log.w(TAG, "Failed to take the help pages offline", it) }
	}
}
