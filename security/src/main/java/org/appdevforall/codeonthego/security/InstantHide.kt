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
import android.util.Log
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import curtains.Curtains
import curtains.OnKeyEventListener
import curtains.OnRootViewAddedListener
import curtains.OnTouchEventListener
import curtains.OnWindowFocusChangedListener
import curtains.keyEventInterceptors
import curtains.onWindowFocusChangedListeners
import curtains.phoneWindow
import curtains.touchEventInterceptors
import org.appdevforall.codeonthego.resources.ImeInput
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
	 * A screen whose gestures and sensors must not hide the IDE: the security settings, where the user
	 * arms and practises them. FLAG_SECURE still applies there.
	 */
	interface GesturesExempt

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
		// To the activity typed in, not one beside it: two windows can be resumed at once.
		ImeInput.setListener { view -> view.context.activity()?.let { controllers[it]?.onImeInput() } }
		if (!dialogsWatched) {
			dialogsWatched = true
			Curtains.onRootViewsChangedListeners += OnRootViewAddedListener(::watchWindow)
		}
	}

	/**
	 * Feeds the input of a dialog's window to the controller of the activity that shows it, as
	 * [InputWatcher] does for the activity's own window: a dialog is a window of its own, whose input
	 * the activity never sees (ADFA-7657). Android has no public way to see every window an app adds,
	 * so Curtains, which LeakCanary also uses, reports each one through hidden APIs.
	 *
	 * A popup window (a menu, a dropdown, the completion list) has no Window to hook, so its input
	 * stays unseen; the Instant Hide summary in Settings warns of it.
	 */
	internal fun watchWindow(rootView: View) {
		val window = rootView.phoneWindow ?: return
		val activity = window.context.activity() ?: return
		if (window === activity.window) return
		// Each show of a dialog attaches its views to a new tree observer, so this listener is added at
		// every show; the window's callback, and with it the interceptors below, lasts.
		rootView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
			controllers[activity]?.onDialogFocusMoved(window, newFocus)
		}
		if (!watchedWindows.add(window)) return
		// Looked up at each event: the dialog outlives neither its activity nor that activity's controller.
		window.touchEventInterceptors += OnTouchEventListener { controllers[activity]?.onTouchEvent(it) }
		window.keyEventInterceptors += OnKeyEventListener { controllers[activity]?.onUserInput() }
		window.onWindowFocusChangedListeners +=
			OnWindowFocusChangedListener { hasFocus -> controllers[activity]?.onDialogFocusChanged(window, hasFocus) }
		// Curtains has no interceptor for these. Wrapped around the callback Curtains installed above, so
		// its interceptors still run.
		window.callback = DialogInputWatcher(window.callback) { controllers[activity]?.onUserInput() }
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
		if (activity is CryptogramActivity || !state.hidden) return false
		if (!activity.isFinishing) showDisguise(activity, disguiseIntent(activity))
		return true
	}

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
	 */
	fun showDisguise(
		activity: Activity,
		disguise: Intent,
	) {
		activity.startActivity(disguise)
		activity.getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
			// A task can be gone by now: Android removes the one the disabled launcher alias started.
			runCatching {
				val base = task.taskInfo.baseIntent.component
				if (base?.className != CryptogramActivity::class.java.name) task.finishAndRemoveTask()
			}.onFailure { e -> Log.w(TAG, "Failed to remove a task while showing the disguise", e) }
		}
		activity.finish()
	}

	/** Whether the soft keyboard shows over [window]. Robolectric has no keyboard, so tests replace it. */
	internal var keyboardShown: (Window) -> Boolean = ::softKeyboardShown

	internal fun softKeyboardShown(window: Window): Boolean =
		ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true

	/**
	 * Re-applies FLAG_SECURE to every activity that has a controller, at once, for a caller that has
	 * just armed or disarmed: another window can stay resumed beside the caller's. Call on the main
	 * thread.
	 */
	fun applyScreenSecurity() {
		controllers.values.toList().forEach { it.applyScreenSecurity() }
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
					gesturesEnabled = activity !is GesturesExempt,
					onHide = onHide,
					state = state,
					keyboardShown = { keyboardShown(it) },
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
	 * Passes every input the window receives to [controller] on its way to the activity: touches for the
	 * gestures, and all of it for the inactivity timer.
	 */
	private class InputWatcher(
		private val delegate: Window.Callback,
		private val controller: SecurityController,
	) : Window.Callback by delegate {
		override fun dispatchTouchEvent(event: MotionEvent): Boolean {
			controller.onTouchEvent(event)
			return delegate.dispatchTouchEvent(event)
		}

		override fun dispatchKeyEvent(event: KeyEvent): Boolean {
			controller.onUserInput()
			return delegate.dispatchKeyEvent(event)
		}

		override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean {
			controller.onUserInput()
			return delegate.dispatchKeyShortcutEvent(event)
		}

		override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
			controller.onUserInput()
			return delegate.dispatchGenericMotionEvent(event)
		}

		override fun dispatchTrackballEvent(event: MotionEvent): Boolean {
			controller.onUserInput()
			return delegate.dispatchTrackballEvent(event)
		}

		// Java default methods: forwarded by hand so the activity's own still run.
		override fun onProvideKeyboardShortcuts(
			data: MutableList<KeyboardShortcutGroup>?,
			menu: Menu?,
			deviceId: Int,
		) = delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

		override fun onPointerCaptureChanged(hasCapture: Boolean) = delegate.onPointerCaptureChanged(hasCapture)

		override fun onWindowFocusChanged(hasFocus: Boolean) {
			controller.onWindowFocusChanged(hasFocus)
			delegate.onWindowFocusChanged(hasFocus)
		}
	}

	/** Reports a dialog's mouse-wheel, trackball and key-shortcut input to the inactivity timer. */
	private class DialogInputWatcher(
		private val delegate: Window.Callback,
		private val onInput: () -> Unit,
	) : Window.Callback by delegate {
		override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
			onInput()
			return delegate.dispatchGenericMotionEvent(event)
		}

		override fun dispatchTrackballEvent(event: MotionEvent): Boolean {
			onInput()
			return delegate.dispatchTrackballEvent(event)
		}

		override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean {
			onInput()
			return delegate.dispatchKeyShortcutEvent(event)
		}

		// Java default methods: forwarded by hand so the dialog's own still run.
		override fun onProvideKeyboardShortcuts(
			data: MutableList<KeyboardShortcutGroup>?,
			menu: Menu?,
			deviceId: Int,
		) = delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

		override fun onPointerCaptureChanged(hasCapture: Boolean) = delegate.onPointerCaptureChanged(hasCapture)
	}
}
