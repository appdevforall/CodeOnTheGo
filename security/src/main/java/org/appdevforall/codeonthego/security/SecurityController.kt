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
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import org.appdevforall.codeonthego.resources.ImeInput
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Drives the Instant Hide (ADFA-40) triggers for one IDE activity: the three-finger tap, the
 * screen-off broadcast, the face-down sensor, and the inactivity timer. Any of them engages the
 * disguise. It also applies FLAG_SECURE while Instant Hide is armed (masking the IDE in Recents and
 * blocking screenshots), unless the testing override file is present, in which case it leaves
 * screenshots working and warns once.
 *
 * [InstantHide] mounts one on every activity and forwards its lifecycle and input.
 *
 * @param gesturesEnabled false where the triggers must not fire; FLAG_SECURE still applies.
 * @param onHide runs on every hide, before the disguise starts.
 * @param keyboardShown whether the soft keyboard shows over a window: the activity's, or a dialog's.
 */
internal class SecurityController(
	private val activity: Activity,
	private val gesturesEnabled: Boolean,
	private val onHide: (Context) -> Unit,
	private val state: HideState,
	private val keyboardShown: (Window) -> Boolean,
) {
	companion object {
		private const val TAG = "SecurityController"
		private const val INACTIVITY_TIMEOUT_MS = 60_000L
	}

	private val enabled: Boolean get() = state.armed

	private val triggersOn: Boolean get() = enabled && gesturesEnabled

	private var hideDetector: GestureDetectorHelper.ThreeFingerTapDetector? = null
	private var screenOffReceiver: BroadcastReceiver? = null

	private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
	private val gravitySensor =
		sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
			?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
	private val faceDown = FaceDownDetector()

	private val inactivityHandler = Handler(Looper.getMainLooper())
	private val inactivityRunnable =
		Runnable {
			if (userMayBeActive()) resetInactivityTimer() else triggerInstantHide()
		}

	private var advisoryShown = false

	private var resumed = false

	// The key that closes the soft keyboard reaches the keyboard's window, not this one, so the
	// keyboard's opening and closing count as input. Either one lays the window out again.
	private var keyboardWasShown = false
	private val keyboardWatcher =
		ViewTreeObserver.OnGlobalLayoutListener {
			val shown = keyboardShown(activity.window)
			if (shown != keyboardWasShown) {
				keyboardWasShown = shown
				onUserInput()
			}
		}

	// Soft-keyboard typing in a text field reaches the field, not the window. A field that code fills
	// while no keyboard shows is not the user typing.
	private val fieldWatcher =
		object : TextWatcher {
			override fun beforeTextChanged(
				s: CharSequence?,
				start: Int,
				count: Int,
				after: Int,
			) {}

			override fun onTextChanged(
				s: CharSequence?,
				start: Int,
				before: Int,
				count: Int,
			) {}

			override fun afterTextChanged(s: Editable?) {
				if (keyboardShown(activity.window)) onUserInput()
			}
		}
	private var watchedField: EditText? = null
	private val focusWatcher =
		ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus -> watchField(newFocus) }

	// A dialog of this activity that has the focus; its input reaches this controller through
	// InstantHide.watchWindow. Typing into one of its text fields is a change to that field, as above.
	private var focusedDialog: Window? = null
	private val dialogFieldWatcher =
		object : TextWatcher {
			override fun beforeTextChanged(
				s: CharSequence?,
				start: Int,
				count: Int,
				after: Int,
			) {}

			override fun onTextChanged(
				s: CharSequence?,
				start: Int,
				before: Int,
				count: Int,
			) {}

			override fun afterTextChanged(s: Editable?) {
				val dialog = focusedDialog ?: return
				if (keyboardShown(dialog)) onUserInput()
			}
		}
	private var watchedDialogField: EditText? = null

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
		if (!gesturesEnabled) return
		// The screen-off receiver must survive onPause (the pause races the screen-off broadcast), so
		// it is registered once here and torn down only in onDestroy.
		if (screenOffReceiver == null) {
			screenOffReceiver =
				object : BroadcastReceiver() {
					override fun onReceive(
						context: Context?,
						intent: Intent?,
					) {
						if (intent?.action == Intent.ACTION_SCREEN_OFF && enabled) triggerInstantHide()
					}
				}
			activity.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
		}

		if (enabled) {
			hideDetector = GestureDetectorHelper.ThreeFingerTapDetector(activity) { triggerInstantHide() }
			faceDown.reset()
			gravitySensor?.let { sensorManager?.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI) }
			keyboardWasShown = keyboardShown(activity.window)
			activity.window.decorView.viewTreeObserver.apply {
				addOnGlobalLayoutListener(keyboardWatcher)
				addOnGlobalFocusChangeListener(focusWatcher)
			}
			// Focus restored with the window raises no focus change.
			watchField(activity.currentFocus)
			resumed = true
			resetInactivityTimer()
		} else {
			hideDetector = null
		}
	}

	fun onPause() {
		resumed = false
		sensorManager?.unregisterListener(sensorListener)
		activity.window.decorView.viewTreeObserver.apply {
			removeOnGlobalLayoutListener(keyboardWatcher)
			removeOnGlobalFocusChangeListener(focusWatcher)
		}
		watchField(null)
		// A dialog need not report losing the focus when another activity covers this one.
		focusedDialog = null
		watchDialogField(null)
		stopInactivityTimer()
	}

	fun onDestroy() {
		sensorManager?.unregisterListener(sensorListener)
		stopInactivityTimer()
		screenOffReceiver?.let {
			runCatching { activity.unregisterReceiver(it) }
				.onFailure { e -> Log.w(TAG, "Failed to unregister the screen-off receiver", e) }
			screenOffReceiver = null
		}
	}

	fun onTouchEvent(ev: MotionEvent) {
		if (!triggersOn) return
		resetInactivityTimer()
		hideDetector?.onTouchEvent(ev)
	}

	/** Any input other than a touch on the activity's window: a key, a mouse or trackball move. */
	fun onUserInput() {
		if (triggersOn) resetInactivityTimer()
	}

	/** Soft-keyboard typing in a view of this activity, reported by [ImeInput]. */
	fun onImeInput() {
		// Only a resumed screen runs the timer; another window can stay resumed beside this one.
		if (resumed) onUserInput()
	}

	/** The window getting the focus back from a dialog or popup, which took input the window never saw. */
	fun onWindowFocusChanged(hasFocus: Boolean) {
		if (!hasFocus) return
		// A dismissed dialog need not report its loss of focus.
		focusedDialog = null
		watchDialogField(null)
		onUserInput()
	}

	/** A dialog of this activity gaining or losing the focus. */
	fun onDialogFocusChanged(
		dialog: Window,
		hasFocus: Boolean,
	) {
		if (hasFocus) {
			focusedDialog = dialog
			watchDialogField(dialog.currentFocus)
		} else if (focusedDialog === dialog) {
			// A second dialog can take the focus before the first reports losing it.
			focusedDialog = null
			watchDialogField(null)
		}
	}

	/** The focus moving between the views of a dialog of this activity. */
	fun onDialogFocusMoved(
		dialog: Window,
		newFocus: View?,
	) {
		if (focusedDialog === dialog) watchDialogField(newFocus)
	}

	private fun resetInactivityTimer() {
		stopInactivityTimer()
		if (triggersOn) inactivityHandler.postDelayed(inactivityRunnable, INACTIVITY_TIMEOUT_MS)
	}

	/**
	 * Whether the user may still be at the screen although no input reached this activity: working in a
	 * window whose input is not seen (a popup menu or dropdown, a system dialog), which holds the focus,
	 * or typing on the soft keyboard into a view whose typing is not seen (a Compose field, a WebView, a
	 * plugin's view). A dialog's input is seen, so a dialog left open no longer keeps the screen up; nor
	 * does a keyboard left open over a text field, the editor or the terminal. A phone left like that
	 * still hides when its screen times out, through the screen-off trigger. Closing the popup or the
	 * keyboard restarts the minute.
	 */
	private fun userMayBeActive(): Boolean {
		// A dialog dismissed into a window whose input is not seen (a system dialog) need not report losing
		// the focus, and the activity does not get it back.
		val dialog = focusedDialog?.takeIf { it.decorView.isAttachedToWindow }
		if (dialog == null && !activity.hasWindowFocus()) return true
		// A focused dialog is the keyboard's target, so the keyboard shows over its window, and the
		// activity's focused view, behind it, takes no typing.
		return if (dialog != null) {
			keyboardShown(dialog) && !typingSeenIn(dialog.currentFocus)
		} else {
			keyboardShown(activity.window) && !typingSeenIn(activity.currentFocus)
		}
	}

	private fun typingSeenIn(view: View?): Boolean = view is EditText || (view != null && ImeInput.isWatched(view))

	private fun watchField(view: View?) {
		watchedField?.removeTextChangedListener(fieldWatcher)
		watchedField = (view as? EditText)?.also { it.addTextChangedListener(fieldWatcher) }
	}

	private fun watchDialogField(view: View?) {
		watchedDialogField?.removeTextChangedListener(dialogFieldWatcher)
		watchedDialogField = (view as? EditText)?.also { it.addTextChangedListener(dialogFieldWatcher) }
	}

	private fun stopInactivityTimer() = inactivityHandler.removeCallbacks(inactivityRunnable)

	private fun triggerInstantHide() {
		// Every IDE activity keeps a screen-off receiver while paused, so one broadcast reaches them all;
		// the first hides, and a second would restart the disguise and reset its puzzle.
		if (!enabled || state.hidden || activity.isFinishing) return
		state.hidden = true
		LauncherAliasManager.setStealthMode(activity, true)
		// Floating windows and notifications outlive the activity; they must not show the IDE.
		// Best effort: one failing clean-up must not keep the disguise from starting.
		runCatching { onHide(activity.applicationContext) }
			.onFailure { e -> Log.e(TAG, "Failed to close the app's floating windows on hide", e) }
		runCatching { NeutralNotifications.mask(activity) }
			.onFailure { e -> Log.e(TAG, "Failed to mask the notifications on hide", e) }
		InstantHide.showDisguise(activity, InstantHide.newDisguiseIntent(activity))
	}
}
