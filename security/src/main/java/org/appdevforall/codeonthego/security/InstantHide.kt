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
import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.Window
import curtains.Curtains
import curtains.DispatchState
import curtains.OnRootViewAddedListener
import curtains.TouchEventInterceptor
import curtains.phoneWindow
import curtains.touchEventInterceptors
import java.util.Collections
import java.util.WeakHashMap

/**
 * Instant Hide (ADFA-40) on every screen of the app. It is mounted once, from the Application, rather
 * than on a base class, so a screen with another base class (the terminal, onboarding) or an entry
 * point added later cannot be left out: while the disguise is engaged no activity but the disguise
 * shows, and while it is armed every screen gets the triggers and FLAG_SECURE.
 */
object InstantHide {
	private const val TAG = "InstantHide"

	/**
	 * A screen whose gestures and sensors must not hide the IDE while [gesturesExempt]: where the user
	 * arms and practises them. FLAG_SECURE still applies there.
	 */
	interface GesturesExempt {
		/** Read at each trigger. A screen exempt only part of the time, such as one page of Settings, overrides it. */
		val gesturesExempt: Boolean get() = true
	}

	internal var state: HideState = PreferencesHideState

	/**
	 * Whether the disguise is engaged. Work that resumes after a suspension (a save, a load) checks
	 * this before showing anything outside the activity, such as a floating window: the hide's
	 * clean-up only closes what existed when it ran.
	 */
	val isHidden: Boolean
		get() = state.hidden

	internal val controllers = WeakHashMap<Activity, SecurityController>()
	private var onHide: (Context) -> Unit = {}

	private var dialogsWatched = false
	private val watchedWindows: MutableSet<Window> = Collections.newSetFromMap(WeakHashMap())

	/** Null until [register]. */
	private var application: Application? = null

	// The Application's, not an activity's: the process can outlive its last activity, as a build or the
	// terminal does a swiped-away task, and one broadcast must hide once.
	private val screenOffReceiver =
		object : BroadcastReceiver() {
			override fun onReceive(
				context: Context?,
				intent: Intent?,
			) {
				if (intent?.action == Intent.ACTION_SCREEN_OFF) hideFrom(controllers.values)
			}
		}
	private var screenOffRegistered = false

	// Not an activity's either: a floating window shows code over another app with every activity paused.
	private val faceDown = FaceDownDetector()
	private val faceDownListener =
		object : SensorEventListener {
			override fun onSensorChanged(event: SensorEvent) {
				if (faceDown.onGravityZ(event.values[2])) hideFrom(resumedScreens())
			}

			override fun onAccuracyChanged(
				sensor: Sensor?,
				accuracy: Int,
			) = Unit
		}
	private var faceDownRegistered = false
	private var floatingShown = false

	private var onSecure: (Boolean) -> Unit = {}

	/**
	 * @param onSecure told whether what the app shows outside its activities must stay out of screenshots, as
	 *   FLAG_SECURE keeps the activities; at once, and again whenever it may have changed.
	 * @param onHide closes what the app shows outside its activities, such as floating windows; runs on
	 *   every hide, before the disguise starts.
	 */
	fun register(
		application: Application,
		onSecure: (Boolean) -> Unit = {},
		onHide: (Context) -> Unit,
	) {
		this.onSecure = onSecure
		this.onHide = onHide
		this.application = application
		application.registerActivityLifecycleCallbacks(Callbacks)
		if (!dialogsWatched) {
			dialogsWatched = true
			Curtains.onRootViewsChangedListeners += OnRootViewAddedListener(::watchWindow)
		}
		refresh()
	}

	/**
	 * Feeds the touches on a dialog's window to the controller of the activity that shows it, as
	 * [InputWatcher] does for the activity's own window, so a three-finger tap on a dialog hides: a dialog
	 * is a window of its own, whose touches the activity never sees (ADFA-7657). Android has no public
	 * way to see every window an app adds, so Curtains, which LeakCanary also uses, reports each one
	 * through hidden APIs.
	 *
	 * A popup window (a menu, a dropdown, the completion list) has no Window to hook, so a tap on it
	 * stays unseen.
	 */
	internal fun watchWindow(rootView: View) {
		val window = rootView.phoneWindow ?: return
		val activity = window.context.activity() ?: return
		if (window === activity.window || !watchedWindows.add(window)) return
		// Looked up at each event: the dialog outlives neither its activity nor that activity's controller.
		val filter =
			HideTouchFilter({ controllers[activity]?.triggersOn == true }) {
				noteFingers(it)
				controllers[activity]?.onTouchEvent(it)
			}
		var heldDown: MotionEvent? = null
		window.touchEventInterceptors +=
			TouchEventInterceptor { event, dispatch ->
				filter.pass<DispatchState>(event, withheld = DispatchState.Consumed) { passed ->
					if (passed.actionMasked == MotionEvent.ACTION_DOWN) {
						heldDown = if (closesTooSoon(rootView, passed)) MotionEvent.obtain(passed) else null
					}
					val down = heldDown ?: return@pass dispatch(passed)
					// The filter's cancel ends here too: the dialog never got the touch it would cancel.
					if (passed.actionMasked != MotionEvent.ACTION_UP) return@pass DispatchState.Consumed
					heldDown = null
					dispatch(down)
					dispatch(passed)
				}
			}
	}

	/**
	 * Android 9 closes a dialog as the first finger lands outside it, before a three-finger tap's other
	 * fingers do. While armed, that touch waits for the last finger to lift, when Android 10+ closes one.
	 */
	private fun closesTooSoon(
		dialogView: View,
		down: MotionEvent,
	): Boolean =
		Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
			state.armed &&
			!(down.x >= 0 && down.x < dialogView.width && down.y >= 0 && down.y < dialogView.height)

	private fun noteFingers(event: MotionEvent) {
		if (event.pointerCount >= GestureDetectorHelper.REQUIRED_POINTER_COUNT) GestureDetectorHelper.threeFingersSeen = true
	}

	private fun Context.activity(): Activity? {
		var context: Context? = this
		while (context is ContextWrapper) {
			if (context is Activity) return context
			context = context.baseContext
		}
		return null
	}

	/** Brings what needs no activity in line with whether the feature is armed. */
	private fun refresh() {
		watchScreenOff()
		watchFaceDown()
		onSecure(state.armed && !SecurityOverride.isScreenshotBlockingDisabled())
	}

	/** Keeps the face-down trigger running while a floating [shown] window has the IDE on show without a screen. */
	fun floatingWindowsShown(shown: Boolean) {
		floatingShown = shown
		watchFaceDown()
	}

	/**
	 * Makes the filter for one floating window's touches, so a three-finger tap on it hides as one on a screen
	 * does ([HideTouchFilter]). The filter takes a touch and what passes one on to the window's content.
	 */
	fun floatingTouchFilter(windowContext: Context): (MotionEvent, (MotionEvent) -> Boolean) -> Boolean {
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(windowContext) { hideFrom(resumedScreens()) }
		val triggersOn = { state.armed && resumedScreens().let { screens -> screens.isEmpty() || screens.any { it.triggersOn } } }
		val filter = HideTouchFilter(triggersOn) { if (triggersOn()) detector.onTouchEvent(it) }
		return { event, dispatch -> filter.pass(event, withheld = true, dispatch) }
	}

	private fun resumedScreens() = controllers.values.filter { it.resumed }

	// The sensor only while armed, and only while the IDE is on show: it drains the battery.
	private fun watchFaceDown() {
		val sensors = application?.getSystemService(SensorManager::class.java) ?: return
		val on = state.armed && (floatingShown || resumedScreens().isNotEmpty())
		if (on == faceDownRegistered) return
		faceDownRegistered = on
		if (!on) return sensors.unregisterListener(faceDownListener)
		faceDown.reset()
		val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
		sensors.registerListener(faceDownListener, sensor, SensorManager.SENSOR_DELAY_UI)
	}

	/** Listens for the screen going off only while armed: a user who never arms runs nothing here. */
	private fun watchScreenOff() {
		val app = application ?: return
		val armed = state.armed
		if (armed == screenOffRegistered) return
		if (armed) {
			app.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
		} else {
			runCatching { app.unregisterReceiver(screenOffReceiver) }
				.onFailure { e -> Log.w(TAG, "Failed to unregister the screen-off receiver", e) }
		}
		screenOffRegistered = armed
	}

	/**
	 * Hides from the first of [screens] that is not exempt, or from the Application when there is none, as
	 * after the user swiped the app's task away.
	 */
	private fun hideFrom(screens: Collection<SecurityController>) {
		val open = screens.filterNot { it.finishing }
		if (open.isEmpty()) application?.let(::hide) else open.firstOrNull { it.triggersOn }?.triggerInstantHide()
	}

	/** Engages the disguise from [context], an activity or, with none open, the Application. Does nothing once hidden. */
	internal fun hide(context: Context) {
		// A second hide would restart the disguise and reset its puzzle.
		// A hidden flag that can't be read or saved goes on to hide.
		if (!state.armed || runCatching { state.hidden }.getOrDefault(false)) return
		val saved = runCatching { state.hidden = true }.onFailure { e -> Log.w(TAG, "Failed to record the hidden state", e) }.isSuccess
		LauncherAliasManager.setStealthMode(context, true)
		// Floating windows and notifications outlive the activity; they must not show the IDE.
		// Best effort: one failing clean-up must not keep the disguise from starting.
		runCatching { onHide(context.applicationContext) }
			.onFailure { e -> Log.e(TAG, "Failed to close the app's floating windows on hide", e) }
		runCatching { NeutralNotifications.mask(context) }
			.onFailure { e -> Log.e(TAG, "Failed to mask the notifications on hide", e) }
		// Android refused the disguise, or the start threw: the IDE ends itself rather than run on behind the
		// hide. The disguise shows the next time the app is opened. A flag that wasn't saved can't tell the
		// disguise to end the IDE either, so the IDE ends itself then too, whatever the flag reads.
		val shown = runCatching { showDisguise(context, newDisguiseIntent(context)) }.getOrDefault(false)
		if (!shown || !saved) DisguiseProcess.endIdeHere(context.applicationContext, saved)
	}

	/**
	 * Shows the disguise and finishes [activity] if the disguise is engaged. An entry point whose
	 * onCreate does work calls this right after `super.onCreate` and returns when it is true, so the
	 * work never starts; the lifecycle callback has already redirected, and this does not repeat it.
	 */
	fun redirectIfHidden(activity: Activity): Boolean {
		if (activity is CryptogramActivity || !(state.hidden || stealthIconShows(activity))) return false
		if (!activity.isFinishing) showDisguise(activity, disguiseIntent(activity))
		return true
	}

	/**
	 * The stealth icon outlasts a hidden flag that wasn't saved, so an IDE screen opened while it shows,
	 * as by a tap on it, goes to the disguise too. A launcher that can't be read counts as showing it.
	 */
	private fun stealthIconShows(context: Context): Boolean =
		runCatching { LauncherAliasManager.isStealthModeActive(context) }.getOrDefault(true)

	/**
	 * Brings the disguise forward. A running one is reused rather than recreated, so a link or a file
	 * opened while hidden does not reset the puzzle.
	 */
	fun disguiseIntent(context: Context): Intent =
		Intent(context, CryptogramActivity::class.java).addFlags(
			Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
		)

	/** Starts the disguise with a new puzzle, as a hide does. */
	fun newDisguiseIntent(context: Context): Intent =
		Intent(context, CryptogramActivity::class.java).addFlags(
			Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
		)

	/**
	 * Starts [disguise], removes the app's other tasks, and finishes [context] if it is an activity. The
	 * disguise has a task of its own, so the IDE's task stays behind it in Recents unless removed here; the
	 * activity is finished as well in case it runs in another app's task, which is not the app's to remove.
	 *
	 * @return whether the disguise's task is there. Android starts no activity for an app with none on
	 *   screen, as when a hide comes as the screen goes off, and says so to no one but logcat.
	 */
	fun showDisguise(
		context: Context,
		disguise: Intent,
	): Boolean {
		context.startActivity(disguise)
		var shown = false
		context.getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
			// A task can be gone by now: Android removes the one the disabled launcher alias started. That
			// happens on a normal hide, so it is not logged: a line on each hide would tell logcat of it.
			runCatching {
				val base = task.taskInfo.baseIntent.component
				if (base?.className == CryptogramActivity::class.java.name) shown = true else task.finishAndRemoveTask()
			}
		}
		(context as? Activity)?.finish()
		return shown
	}

	/**
	 * Re-applies FLAG_SECURE and starts or stops the triggers, on every activity that has a controller and
	 * outside them, at once, for a caller that has just armed or disarmed: another window can stay resumed
	 * beside the caller's, and would otherwise wait for its next resume. Call on the main thread.
	 */
	fun armedChanged() {
		refresh()
		controllers.values.toList().forEach {
			it.applyScreenSecurity()
			it.refreshTriggers()
		}
	}

	private object Callbacks : Application.ActivityLifecycleCallbacks {
		override fun onActivityCreated(
			activity: Activity,
			savedInstanceState: Bundle?,
		) {
			if (activity is CryptogramActivity || redirectIfHidden(activity)) return
			val controller =
				SecurityController(
					activity,
					gesturesEnabled = { (activity as? GesturesExempt)?.gesturesExempt != true },
					state = state,
				)
			controllers[activity] = controller
			activity.window.callback = InputWatcher(activity.window.callback, controller)
		}

		override fun onActivityResumed(activity: Activity) {
			// An IDE screen left in another app's task when the disguise engaged.
			if (redirectIfHidden(activity)) return
			controllers[activity]?.apply {
				applyScreenSecurity()
				onResume()
			}
			// A phone already face down as a screen opens must not hide it.
			faceDown.reset()
			// The Application may have started before the first unlock, when the setting can't be read.
			refresh()
		}

		override fun onActivityPaused(activity: Activity) {
			controllers[activity]?.onPause()
			watchFaceDown()
		}

		override fun onActivityDestroyed(activity: Activity) {
			controllers.remove(activity)
		}

		override fun onActivityStarted(activity: Activity) = Unit

		override fun onActivityStopped(activity: Activity) = Unit

		override fun onActivitySaveInstanceState(
			activity: Activity,
			outState: Bundle,
		) = Unit
	}

	/** Passes every touch the window receives to [controller], for the gestures, on its way to the activity ([HideTouchFilter]). */
	private class InputWatcher(
		private val delegate: Window.Callback,
		private val controller: SecurityController,
	) : Window.Callback by delegate {
		private val filter = HideTouchFilter({ controller.triggersOn }, controller::onTouchEvent)

		override fun dispatchTouchEvent(event: MotionEvent): Boolean {
			noteFingers(event)
			return filter.pass(event, withheld = true, delegate::dispatchTouchEvent)
		}

		// Java default methods: forwarded by hand so the activity's own still run.
		override fun onProvideKeyboardShortcuts(
			data: MutableList<KeyboardShortcutGroup>?,
			menu: Menu?,
			deviceId: Int,
		) = delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

		override fun onPointerCaptureChanged(hasCapture: Boolean) = delegate.onPointerCaptureChanged(hasCapture)
	}
}
