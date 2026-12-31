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
	 * Whether the disguise is engaged: hidden, or neutralized, since a wipe clears the hidden flag with
	 * the rest of the settings. Work that resumes after a suspension (a save, a load) checks this before
	 * showing anything outside the activity, such as a floating window: the clean-up of a hide or a wipe
	 * only closes what existed when it ran. A hidden flag that can't be read counts as [failClosed] says,
	 * and a neutralized check that fails counts as neutralized.
	 */
	fun isHidden(context: Context): Boolean = isHidden(context, state)

	/** [isHidden] read from [state], for a caller given its own. */
	internal fun isHidden(
		context: Context,
		state: HideState,
	): Boolean =
		runCatching { state.hidden }.getOrElse { failClosed(state) } ||
			runCatching { state.neutralized(context) }.getOrDefault(true)

	// A read that fails counts as on, so every trigger still hides: an error hides.
	private val armed: Boolean get() = runCatching { state.armed }.getOrDefault(true)
	private val wipeArmed: Boolean get() = runCatching { state.wipeArmed }.getOrDefault(true)

	internal val controllers = WeakHashMap<Activity, SecurityController>()
	private var onHide: (context: Context, quiet: Boolean) -> Unit = { _, _ -> }
	private var onConceal: (context: Context, quiet: Boolean) -> Unit = { _, _ -> }
	private var onReveal: (Context) -> Unit = {}

	private var windowsWatched = false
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
	 * What a hidden flag that can't be read counts as: hidden while Instant Hide or Instant Wipe is on, or
	 * when that can't be read either. A user who armed either may be in danger, so an error hides; a user
	 * who armed neither is not locked out by one. Not for the neutralized check: a wipe and a data clear
	 * both leave the features off, so a failed one counts as neutralized whatever they read.
	 */
	internal fun failClosed(state: HideState): Boolean = runCatching { state.armed || state.wipeArmed }.getOrDefault(true)

	/**
	 * Also starts the check for a wiped install ([Neutralization]), so the first screen rarely waits.
	 *
	 * @param onSecure told whether what the app shows outside its activities must stay out of screenshots, as
	 *   FLAG_SECURE keeps the activities; at once, and again whenever it may have changed.
	 * @param onConceal removes what would show the IDE from outside the app, such as launcher
	 *   shortcuts (ADFA-7375); runs on every hide and wipe, right after the hidden flag is set and
	 *   before the launcher aliases are swapped, so nothing that can fail runs before it. When `quiet` is
	 *   true (a real wipe) it must not log.
	 * @param onReveal brings back what [onConceal] removed; runs when the exit gesture ends a hide,
	 *   after the default alias is restored.
	 * @param onHide closes what the app shows outside its activities, such as floating windows; runs on
	 *   every hide, before the disguise starts. When `quiet` is true (a real wipe) it must not log.
	 */
	fun register(
		application: Application,
		onSecure: (Boolean) -> Unit = {},
		onConceal: (context: Context, quiet: Boolean) -> Unit = { _, _ -> },
		onReveal: (Context) -> Unit = {},
		onHide: (context: Context, quiet: Boolean) -> Unit,
	) {
		this.onConceal = onConceal
		this.onReveal = onReveal
		Neutralization.prefetch(application)
		this.onSecure = onSecure
		this.onHide = onHide
		this.application = application
		application.registerActivityLifecycleCallbacks(Callbacks)
		if (!windowsWatched) {
			windowsWatched = true
			Curtains.onRootViewsChangedListeners += OnRootViewAddedListener(::watchWindow)
		}
		refresh()
	}

	/**
	 * Feeds the touches on a dialog's window to the controller of the activity that shows it, as
	 * [InputWatcher] does for the activity's own window, so a three-finger tap on a dialog hides: a dialog
	 * is a window of its own, whose touches the activity never sees (ADFA-7657). Android has no public
	 * way to see every window an app adds, so Curtains, which LeakCanary also uses, reports each one
	 * through hidden APIs. A popup has no Window, so [watchPopup] does the same for one.
	 */
	internal fun watchWindow(rootView: View) {
		val window = rootView.phoneWindow ?: return watchPopup(rootView)
		val activity = window.context.activity() ?: return
		if (window === activity.window) return
		if (armed) getEveryFinger(rootView)
		if (!watchedWindows.add(window)) return
		// Looked up at each event: the dialog outlives neither its activity nor that activity's controller.
		val filter =
			HideTouchFilter(activity, { controllers[activity]?.triggersOn == true }) {
				noteFingers(it)
				controllers[activity]?.onTouchEvent(it)
			}
		val held = HeldTouch<DispatchState>(DispatchState.Consumed) { Build.VERSION.SDK_INT == Build.VERSION_CODES.P && eitherArmed }
		window.touchEventInterceptors +=
			TouchEventInterceptor { event, dispatch ->
				filter.pass<DispatchState>(event, withheld = DispatchState.Consumed) { held.pass(rootView, it, dispatch) }
			}
	}

	/** The three-finger tap over more than one window. Each window's [HideTouchFilter] feeds it. */
	internal val sharedTap = SharedTap { hideFrom(resumedScreens()) }

	private val eitherArmed: Boolean get() = armed || wipeArmed

	/**
	 * Watches a popup window: a menu, a dropdown, the editor's completion list, a help tooltip (ADFA-7797).
	 * One can belong to a floating window as well as to a screen, so it follows a floating window's rules.
	 * With neither feature on, it is left as Android made it.
	 */
	private fun watchPopup(rootView: View) {
		if (!eitherArmed) return
		val popup = popupWindowOf(rootView) ?: return
		val filter = floatingTouchFilter(rootView.context)
		val held = HeldTouch(consumed = true) { eitherArmed }
		popup.watchTouches(rootView) { event, dispatch -> filter(event) { held.pass(rootView, it, dispatch) } }
	}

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
		onSecure(armed && !SecurityOverride.isScreenshotBlockingDisabled())
	}

	/** Keeps the face-down trigger running while a floating [shown] window has the IDE on show without a screen. */
	fun floatingWindowsShown(shown: Boolean) {
		floatingShown = shown
		watchFaceDown()
	}

	/**
	 * Makes the filter for the touches of one floating window or popup, so a three-finger tap on it hides as
	 * one on a screen does ([HideTouchFilter]), and a circle wipes (ADFA-6510). The filter takes a touch and
	 * what passes one on to the window's content.
	 */
	fun floatingTouchFilter(windowContext: Context): (MotionEvent, (MotionEvent) -> Boolean) -> Boolean {
		val detector = GestureDetectorHelper.ThreeFingerTapDetector(windowContext) { hideFrom(resumedScreens()) }
		val triggersOn = { armed && resumedScreens().let { screens -> screens.isEmpty() || screens.any { it.triggersOn } } }
		val circle = GestureDetectorHelper.CircleGestureDetector(windowContext) { wipeFromFloating() }
		val filter =
			HideTouchFilter(windowContext, triggersOn) {
				if (triggersOn()) detector.onTouchEvent(it)
				if (floatingWipeOn) circle.onTouchEvent(it)
			}
		return { event, dispatch -> filter.pass(event, withheld = true, dispatch) }
	}

	private fun resumedScreens() = controllers.values.filter { it.resumed }

	// The sensor only while armed, and only while the IDE is on show: it drains the battery.
	private fun watchFaceDown() {
		val sensors = application?.getSystemService(SensorManager::class.java) ?: return
		val on = armed && (floatingShown || resumedScreens().isNotEmpty())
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
		val armed = armed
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

	// Stricter than the hide, since a wipe can't be undone: off while an exempt screen is started, not only
	// resumed. In split screen on Android 9, practice still shows, saying nothing is deleted, once paused.
	private val floatingWipeOn: Boolean get() = wipeArmed && controllers.values.none { it.exemptShowing }

	/** Wipes from the IDE screen resumed, or from the Application when there is none. */
	private fun wipeFromFloating() {
		if (!floatingWipeOn) return
		val screen = resumedScreens().firstOrNull { !it.finishing }
		if (screen != null) screen.triggerInstantWipe() else application?.let(::wipe)
	}

	/** Engages Instant Wipe from [context], an activity or, with none on screen, the Application. */
	internal fun wipe(context: Context) {
		if (wipeArmed) (context.applicationContext as? WipeServiceProvider)?.wipeService?.trigger(context)
	}

	/** Engages the disguise from [context], an activity or, with none open, the Application. Does nothing once hidden. */
	internal fun hide(context: Context) {
		// A second hide would restart the disguise and reset its puzzle; one on a wiped install would write
		// back the settings the wipe deleted. A hidden flag that can't be read or saved goes on to hide.
		if (!armed || runCatching { state.hidden || state.neutralized(context) }.getOrDefault(false)) return
		val saved = runCatching { state.hidden = true }.onFailure { e -> Log.w(TAG, "Failed to record the hidden state", e) }.isSuccess
		// Before the alias swap: the launcher shortcuts go first, while nothing has failed yet (ADFA-7375).
		conceal(context.applicationContext)
		LauncherAliasManager.setStealthMode(context, true)
		// Floating windows and notifications outlive the activity; they must not show the IDE.
		// Best effort: one failing clean-up must not keep the disguise from starting.
		hideOutsideActivities(context.applicationContext)
		// Android refused the disguise, or the start threw: the IDE ends itself rather than run on behind the
		// hide. The disguise shows the next time the app is opened. A flag that wasn't saved can't tell the
		// disguise to end the IDE either, so the IDE ends itself then too, whatever the flag reads.
		val shown = runCatching { showDisguise(context, newDisguiseIntent(context)) }.getOrDefault(false)
		if (!shown || !saved) DisguiseProcess.endIdeHere(context.applicationContext, saved)
	}

	/**
	 * Whether the IDE must not show itself: the disguise is engaged, or the install is neutralized
	 * (ADFA-6510). Code outside the activities, such as the launcher shortcuts, checks this. It is
	 * [isHidden], so a read that fails counts as concealed in the same way and never throws.
	 *
	 * When the hidden flag is clear, a call can block: it waits for the check of a wiped install
	 * ([Neutralization]), which it starts if needed. After a wipe in this process it returns true at once.
	 */
	fun isConcealed(context: Context): Boolean = isHidden(context)

	/**
	 * Runs the [register]ed `onConceal`. A failure is swallowed: it must never stop a hide or a wipe. [quiet]
	 * is passed on, for a real wipe: the hook's failure logs would name the wipe.
	 */
	fun conceal(
		context: Context,
		quiet: Boolean = false,
	) {
		runCatching { onConceal(context, quiet) }
	}

	internal fun reveal(context: Context) {
		runCatching { onReveal(context) }
	}

	/**
	 * Shows the disguise and finishes [activity] if the disguise is engaged or the install is
	 * neutralized (ADFA-6510): a wipe, or the tamper fingerprint, leaves it the disguise for good. The
	 * neutralized check is asked only when the hidden flag is clear, and [Neutralization] answers it from
	 * memory. A stealth icon that shows counts too: it outlasts a hidden flag that wasn't saved. An entry
	 * point whose onCreate does work calls this right after `super.onCreate` and returns when it is true,
	 * so the work never starts; the lifecycle callback has already redirected, and this does not repeat it.
	 * Errors count as [isHidden] says.
	 */
	fun redirectIfHidden(activity: Activity): Boolean {
		if (activity is CryptogramActivity) return false
		if (!isHidden(activity) && !stealthIconShows(activity)) return false
		if (!activity.isFinishing) showDisguise(activity, disguiseIntent(activity))
		return true
	}

	/**
	 * The stealth icon outlasts a hidden flag that wasn't saved, so an IDE screen opened while it shows goes
	 * to the disguise too: the real icon off is how it shows. A launcher that can't be read counts as showing it.
	 */
	private fun stealthIconShows(context: Context): Boolean =
		runCatching { !LauncherAliasManager.isRealIconEnabled(context) }.getOrDefault(true)

	/**
	 * Brings the disguise forward. A running one is reused rather than recreated, so a link or a file
	 * opened while hidden does not reset the puzzle.
	 */
	fun disguiseIntent(context: Context): Intent =
		Intent(context, CryptogramActivity::class.java).addFlags(
			Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
		)

	/**
	 * Closes the floating windows and masks the notifications: what outlives the activities when the
	 * disguise engages, by a hide or by a wipe. [quiet] drops the failure logs, for a real wipe: their
	 * stack traces would name the wipe.
	 */
	fun hideOutsideActivities(
		context: Context,
		quiet: Boolean = false,
	) {
		runCatching { onHide(context, quiet) }
			.onFailure { e -> if (!quiet) Log.e(TAG, "Failed to close the app's floating windows on hide", e) }
		runCatching { NeutralNotifications.mask(context) }
			.onFailure { e -> if (!quiet) Log.e(TAG, "Failed to mask the notifications on hide", e) }
	}

	/** Starts the disguise with a new puzzle, as a hide does. */
	fun newDisguiseIntent(context: Context): Intent =
		Intent(context, CryptogramActivity::class.java).addFlags(
			Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
		)

	/**
	 * Starts [disguise], removes the app's other tasks, and finishes [context] if it is an activity. The
	 * disguise has a task of its own, so the IDE's task stays behind it in Recents unless removed here; the
	 * activity is finished as well in case it runs in another app's task, which is not the app's to remove.
	 * [quiet] drops the failure logs, for a real wipe. Throws only if [disguise] cannot start; nothing else
	 * has been done by then.
	 *
	 * @return whether the disguise's task is there. Android starts no activity for an app with none on
	 *   screen, as when a hide comes as the screen goes off, and says so to no one but logcat. Tasks that
	 *   can't be listed count as no disguise.
	 */
	fun showDisguise(
		context: Context,
		disguise: Intent,
		quiet: Boolean = false,
	): Boolean {
		context.startActivity(disguise)
		// The disguise is up from here, so a failure to list the tasks must not keep [context] open.
		val tasks =
			runCatching { context.getSystemService(ActivityManager::class.java)?.appTasks }
				.onFailure { e -> if (!quiet) Log.w(TAG, "Failed to list the app's tasks while showing the disguise", e) }
				.getOrNull()
		var shown = false
		tasks?.forEach { task ->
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
	 * Re-applies the window flags and starts or stops the triggers, on every activity that has a controller and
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
			reread()
			if (activity is CryptogramActivity || redirectIfHidden(activity)) return
			val controller =
				SecurityController(
					activity,
					gesturesEnabled = { (activity as? GesturesExempt)?.gesturesExempt != true },
					state = state,
				)
			controllers[activity] = controller
			activity.window.callback = InputWatcher(activity.window.callback, controller, activity)
		}

		override fun onActivityResumed(activity: Activity) {
			reread()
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

		// Another process may have changed the settings since this one read them: the exit gesture clears
		// the hidden flag in the game's, and an IDE process started again while the game showed holds it
		// set. Every IDE screen reads them again as it opens and resumes (the game, in a process that runs
		// none of these callbacks, does so itself); reads in between come from memory. A failure is left to
		// the reads that follow, which make the same calls, and a read that fails counts as on.
		private fun reread() {
			runCatching { state.reread() }
		}

		override fun onActivityPaused(activity: Activity) {
			controllers[activity]?.onPause()
			watchFaceDown()
		}

		override fun onActivityDestroyed(activity: Activity) {
			controllers.remove(activity)
		}

		override fun onActivityStarted(activity: Activity) {
			controllers[activity]?.started = true
		}

		override fun onActivityStopped(activity: Activity) {
			controllers[activity]?.started = false
		}

		override fun onActivitySaveInstanceState(
			activity: Activity,
			outState: Bundle,
		) = Unit
	}

	/** Passes every touch the window receives to [controller], for the gestures, on its way to the activity ([HideTouchFilter]). */
	private class InputWatcher(
		private val delegate: Window.Callback,
		private val controller: SecurityController,
		private val activity: Activity,
	) : Window.Callback by delegate {
		private val filter = HideTouchFilter(activity, { controller.triggersOn }, controller::onTouchEvent)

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
