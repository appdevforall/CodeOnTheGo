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
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Drives the Instant Hide (ADFA-40) triggers of one IDE activity: the three-finger tap and the face-down
 * sensor. Either engages the disguise, as the screen going off does ([InstantHide]). It also applies
 * FLAG_SECURE while Instant Hide is armed (masking the IDE in Recents and blocking screenshots), unless
 * the testing override file is present, in which case it leaves screenshots working and warns once.
 *
 * [InstantHide] mounts one on every activity and forwards its lifecycle and input.
 *
 * @param gesturesEnabled false where the triggers must not fire, read at each trigger; FLAG_SECURE still
 *   applies.
 */
internal class SecurityController(
	private val activity: Activity,
	private val gesturesEnabled: () -> Boolean,
	private val state: HideState,
) {
	private val enabled: Boolean get() = state.armed

	/** Whether the triggers may fire here now. */
	val triggersOn: Boolean get() = enabled && gesturesEnabled()

	val finishing: Boolean get() = activity.isFinishing

	private var resumed = false

	private var hideDetector: GestureDetectorHelper.ThreeFingerTapDetector? = null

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
	}

	fun onTouchEvent(ev: MotionEvent) {
		if (!triggersOn) return
		hideDetector?.onTouchEvent(ev)
	}

	/** Hides from this activity, unless it is on its way out. */
	fun triggerInstantHide() {
		if (!finishing) InstantHide.hide(activity)
	}
}
