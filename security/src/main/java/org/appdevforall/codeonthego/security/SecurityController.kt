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
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Drives the Instant Hide (ADFA-40) trigger of one IDE activity, the three-finger tap; [InstantHide] has
 * the two that need no activity, the screen going off and the phone turned face down. It also applies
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
	// A read that fails counts as on, so every trigger still hides or wipes: an error hides or wipes.
	private val enabled: Boolean get() = runCatching { state.armed }.getOrDefault(true)
	private val wipeEnabled: Boolean get() = runCatching { state.wipeArmed }.getOrDefault(true)

	/** Whether the triggers may fire here now. */
	val triggersOn: Boolean get() = enabled && gesturesEnabled()

	/** From the activity's start to its stop: longer than [resumed], since a paused screen can still show. */
	var started = false

	/** Whether this is a screen where no gesture counts, and it may be on show. */
	val exemptShowing: Boolean get() = started && !gesturesEnabled()

	val finishing: Boolean get() = activity.isFinishing

	var resumed = false
		private set

	private var hideDetector: GestureDetectorHelper.ThreeFingerTapDetector? = null

	// Created once (the circle detector is stateless between strokes); fed only while Instant Wipe is
	// armed. Independent of Instant Hide -- the two features arm separately.
	private val wipeDetector = GestureDetectorHelper.CircleGestureDetector(activity) { triggerInstantWipe() }

	private var advisoryShown = false

	/** Applies the window flags for whether Instant Hide is armed. Safe to call on any activity; call on every resume. */
	fun applyScreenSecurity() {
		// While armed, the fingers beside the one that landed here first come here too: on the completion list
		// or the keyboard they would go to that window, and none would see three. Android 16 ignores this: SharedTap.
		val split = WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
		activity.window.setFlags(if (enabled) 0 else split, split)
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

	/** Starts or stops the tap detector after an arm or disarm, if this activity is resumed. */
	fun refreshTriggers() {
		if (resumed) startOrStopTriggers()
	}

	private fun startOrStopTriggers() {
		hideDetector = if (enabled) GestureDetectorHelper.ThreeFingerTapDetector(activity) { triggerInstantHide() } else null
	}

	fun onPause() {
		resumed = false
	}

	fun onTouchEvent(ev: MotionEvent) {
		if (!gesturesEnabled()) return
		if (enabled) hideDetector?.onTouchEvent(ev)
		if (wipeEnabled) wipeDetector.onTouchEvent(ev)
	}

	/** Hides from this activity, unless it is on its way out. */
	fun triggerInstantHide() {
		if (!finishing) InstantHide.hide(activity)
	}

	fun triggerInstantWipe() {
		if (!finishing) InstantHide.wipe(activity)
	}
}
