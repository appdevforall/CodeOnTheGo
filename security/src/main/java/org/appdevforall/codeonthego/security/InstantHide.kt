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
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.Window
import curtains.Curtains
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

	private val controllers = WeakHashMap<Activity, SecurityController>()
	private var onHide: (Context) -> Unit = {}

	private var dialogsWatched = false
	private val watchedWindows: MutableSet<Window> = Collections.newSetFromMap(WeakHashMap())

	/**
	 * @param onHide closes what the app shows outside its activities, such as floating windows; runs on
	 *   every hide, before the disguise starts.
	 */
	fun register(
		application: Application,
		onHide: (Context) -> Unit,
	) {
		this.onHide = onHide
		application.registerActivityLifecycleCallbacks(Callbacks)
		if (!dialogsWatched) {
			dialogsWatched = true
			Curtains.onRootViewsChangedListeners += OnRootViewAddedListener(::watchWindow)
		}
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
		window.touchEventInterceptors +=
			TouchEventInterceptor { event, dispatch ->
				controllers[activity]?.onTouchEvent(event)
				if (!isHidden) return@TouchEventInterceptor dispatch(event)
				// The rest of the gesture would click whatever the first finger is on, as an uninstall
				// button, and that could start a screen over the disguise.
				val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
				try {
					dispatch(cancel)
				} finally {
					cancel.recycle()
				}
			}
	}

	private fun Context.activity(): Activity? {
		var context: Context? = this
		while (context is ContextWrapper) {
			if (context is Activity) return context
			context = context.baseContext
		}
		return null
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
	 * Starts [disguise], removes the app's other tasks, and finishes [activity]. The disguise has a task of
	 * its own, so the IDE's task stays behind it in Recents unless removed here; [activity] is finished
	 * as well in case it runs in another app's task, which is not the app's to remove.
	 *
	 * @return whether the disguise's task is there. Android starts no activity for an app with none on
	 *   screen, as when a hide comes as the screen goes off, and says so to no one but logcat.
	 */
	fun showDisguise(
		activity: Activity,
		disguise: Intent,
	): Boolean {
		activity.startActivity(disguise)
		var shown = false
		activity.getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
			// A task can be gone by now: Android removes the one the disabled launcher alias started. That
			// happens on a normal hide, so it is not logged: a line on each hide would tell logcat of it.
			runCatching {
				val base = task.taskInfo.baseIntent.component
				if (base?.className == CryptogramActivity::class.java.name) shown = true else task.finishAndRemoveTask()
			}
		}
		activity.finish()
		return shown
	}

	/**
	 * Re-applies FLAG_SECURE and starts or stops the triggers on every activity that has a controller, at
	 * once, for a caller that has just armed or disarmed: another window can stay resumed beside the
	 * caller's, and would otherwise wait for its next resume. Call on the main thread.
	 */
	fun armedChanged() {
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
					onHide = onHide,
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
		}

		override fun onActivityPaused(activity: Activity) {
			controllers[activity]?.onPause()
		}

		override fun onActivityDestroyed(activity: Activity) {
			controllers.remove(activity)?.onDestroy()
		}

		override fun onActivityStarted(activity: Activity) = Unit

		override fun onActivityStopped(activity: Activity) = Unit

		override fun onActivitySaveInstanceState(
			activity: Activity,
			outState: Bundle,
		) = Unit
	}

	/**
	 * Passes every touch the window receives to [controller], for the gestures, on its way to the activity.
	 * Once hidden, the activity gets a cancel instead.
	 */
	private class InputWatcher(
		private val delegate: Window.Callback,
		private val controller: SecurityController,
	) : Window.Callback by delegate {
		override fun dispatchTouchEvent(event: MotionEvent): Boolean {
			controller.onTouchEvent(event)
			if (!isHidden) return delegate.dispatchTouchEvent(event)
			// The rest of the tap that hid would click whatever the first finger is on, as Run or Delete,
			// and that could start work or a screen over the disguise.
			val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
			return try {
				delegate.dispatchTouchEvent(cancel)
			} finally {
				cancel.recycle()
			}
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
