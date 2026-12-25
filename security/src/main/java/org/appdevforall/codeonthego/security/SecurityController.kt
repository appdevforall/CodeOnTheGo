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

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Drives the Instant Hide (ADFA-40) triggers for one IDE activity: the three-finger tap, the
 * screen-off broadcast and the face-down sensor. Any of them engages the disguise. It also applies FLAG_SECURE while Instant Hide is armed (masking the IDE in Recents and
 * blocking screenshots), unless the testing override file is present, in which case it leaves
 * screenshots working and warns once.
 *
 * [InstantHide] mounts one on every activity and forwards its lifecycle and input.
 *
 * @param gesturesEnabled false where the triggers must not fire, read at each trigger; FLAG_SECURE still
 *   applies.
 * @param onHide covers what outlives the activity (floating windows, notifications); runs on every
 *   hide, before the disguise starts.
 */
internal class SecurityController(
	private val activity: Activity,
	private val gesturesEnabled: () -> Boolean,
	private val onHide: (Context) -> Unit,
	private val state: HideState,
) {
	companion object {
		private const val TAG = "SecurityController"
	}

	// A read that fails counts as on, so every trigger still hides or wipes: an error hides or wipes.
	private val enabled: Boolean get() = runCatching { state.armed }.getOrDefault(true)
	private val wipeEnabled: Boolean get() = runCatching { state.wipeArmed }.getOrDefault(true)

	private val triggersOn: Boolean get() = enabled && gesturesEnabled()

	private var resumed = false

	private var hideDetector: GestureDetectorHelper.ThreeFingerTapDetector? = null
	private var screenOffReceiver: BroadcastReceiver? = null

	// Created once (the circle detector is stateless between strokes); fed only while Instant Wipe is
	// armed. Independent of Instant Hide -- the two features arm separately.
	private val wipeDetector = GestureDetectorHelper.CircleGestureDetector(activity) { triggerInstantWipe() }

	private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
	private val gravitySensor =
		sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
			?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
	private val faceDown = FaceDownDetector()

	private var advisoryShown = false

	private val sensorListener =
		object : SensorEventListener {
			override fun onSensorChanged(event: SensorEvent?) {
				if (event == null || !triggersOn) return
				if (event.sensor.type != Sensor.TYPE_GRAVITY && event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
				if (faceDown.onGravityZ(event.values[2])) triggerInstantHide()
			}

			override fun onAccuracyChanged(
				sensor: Sensor?,
				accuracy: Int,
			) {}
		}

	/** Applies the FLAG_SECURE policy. Safe to call on any activity; call on every resume. */
	fun applyScreenSecurity() {
		val overridden = SecurityOverride.isScreenshotBlockingDisabled()
		if (enabled && !overridden) {
			activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
		} else {
			activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
		}
		if (enabled && overridden && !advisoryShown) {
			advisoryShown = true
			Toast.makeText(activity, ResR.string.instant_hide_screenshot_override, Toast.LENGTH_LONG).show()
		}
	}

	fun onResume() {
		resumed = true
		// The screen-off receiver must survive onPause (the pause races the screen-off broadcast), so
		// it is registered once here and torn down only in onDestroy.
		if (screenOffReceiver == null) {
			screenOffReceiver =
				object : BroadcastReceiver() {
					override fun onReceive(
						context: Context?,
						intent: Intent?,
					) {
						if (intent?.action == Intent.ACTION_SCREEN_OFF && triggersOn) triggerInstantHide()
					}
				}
			activity.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
		}
		startOrStopTriggers()
	}

	/** Starts or stops the tap detector and the sensor after an arm or disarm, if this activity is resumed. */
	fun refreshTriggers() {
		if (resumed) startOrStopTriggers()
	}

	// The sensor only while armed: it would drain the battery of every user who never arms.
	private fun startOrStopTriggers() {
		if (enabled) {
			hideDetector = GestureDetectorHelper.ThreeFingerTapDetector(activity) { triggerInstantHide() }
			faceDown.reset()
			gravitySensor?.let { sensorManager?.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI) }
		} else {
			hideDetector = null
			sensorManager?.unregisterListener(sensorListener)
		}
	}

	fun onPause() {
		resumed = false
		sensorManager?.unregisterListener(sensorListener)
	}

	fun onDestroy() {
		sensorManager?.unregisterListener(sensorListener)
		screenOffReceiver?.let {
			runCatching { activity.unregisterReceiver(it) }
				.onFailure { e -> Log.w(TAG, "Failed to unregister the screen-off receiver", e) }
			screenOffReceiver = null
		}
	}

	fun onTouchEvent(ev: MotionEvent) {
		if (!gesturesEnabled()) return
		if (enabled) hideDetector?.onTouchEvent(ev)
		if (wipeEnabled) wipeDetector.onTouchEvent(ev)
	}

	private fun triggerInstantHide() {
		// Every IDE activity keeps a screen-off receiver while paused, so one broadcast reaches them all;
		// the first hides, and a second would restart the disguise and reset its puzzle.
		// A hidden flag that can't be read or saved goes on to hide.
		if (activity.isFinishing || !enabled || runCatching { state.hidden }.getOrDefault(false)) return
		val saved = runCatching { state.hidden = true }.onFailure { e -> Log.w(TAG, "Failed to record the hidden state", e) }.isSuccess
		LauncherAliasManager.setStealthMode(activity, true)
		// Floating windows and notifications outlive the activity; they must not show the IDE.
		// Best effort: one failing clean-up must not keep the disguise from starting.
		runCatching { onHide(activity.applicationContext) }
		// Android refused the disguise, or the start threw: the IDE ends itself rather than run on behind the
		// hide. The disguise shows the next time the app is opened. A flag that wasn't saved can't tell the
		// disguise to end the IDE either, so the IDE ends itself then too, whatever the flag reads.
		val shown = runCatching { InstantHide.showDisguise(activity, InstantHide.newDisguiseIntent(activity)) }.getOrDefault(false)
		if (!shown || !saved) DisguiseProcess.endIdeHere(activity.applicationContext, saved)
	}

	private fun triggerInstantWipe() {
		if (activity.isFinishing || !wipeEnabled) return
		(activity.applicationContext as? WipeServiceProvider)?.wipeService?.trigger(activity)
	}
}
