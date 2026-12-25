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
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.Window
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

	/**
	 * What a hidden flag that can't be read counts as: hidden while Instant Hide or Instant Wipe is on, or
	 * when that can't be read either. A user who armed either may be in danger, so an error hides; a user
	 * who armed neither is not locked out by one. Not for the neutralized check: a wipe and a data clear
	 * both leave the features off, so a failed one counts as neutralized whatever they read.
	 */
	internal fun failClosed(state: HideState): Boolean = runCatching { state.armed || state.wipeArmed }.getOrDefault(true)

	private val controllers = WeakHashMap<Activity, SecurityController>()
	private var onHide: (context: Context, quiet: Boolean) -> Unit = { _, _ -> }

	/**
	 * Also starts the check for a wiped install ([Neutralization]), so the first screen rarely waits.
	 *
	 * @param onHide closes what the app shows outside its activities, such as floating windows; runs on
	 *   every hide, before the disguise starts. When `quiet` is true (a real wipe) it must not log.
	 */
	fun register(
		application: Application,
		onHide: (context: Context, quiet: Boolean) -> Unit,
	) {
		Neutralization.prefetch(application)
		this.onHide = onHide
		application.registerActivityLifecycleCallbacks(Callbacks)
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
	 * Starts [disguise], removes the app's other tasks, and finishes [activity]. The disguise has a task of
	 * its own, so the IDE's task stays behind it in Recents unless removed here; [activity] is finished
	 * as well in case it runs in another app's task, which is not the app's to remove. [quiet] drops the
	 * failure logs, for a real wipe. Throws only if [disguise] cannot start; nothing else has been done by then.
	 *
	 * @return whether the disguise's task is there. Android starts no activity for an app with none on
	 *   screen, as when a hide comes as the screen goes off, and says so to no one but logcat. Tasks that
	 *   can't be listed count as no disguise.
	 */
	fun showDisguise(
		activity: Activity,
		disguise: Intent,
		quiet: Boolean = false,
	): Boolean {
		activity.startActivity(disguise)
		// The disguise is up from here, so a failure to list the tasks must not keep [activity] open.
		val tasks =
			runCatching { activity.getSystemService(ActivityManager::class.java)?.appTasks }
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
			reread()
			if (activity is CryptogramActivity || redirectIfHidden(activity)) return
			val controller =
				SecurityController(
					activity,
					gesturesEnabled = { (activity as? GesturesExempt)?.gesturesExempt != true },
					onHide = ::hideOutsideActivities,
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
		private val activity: Activity,
	) : Window.Callback by delegate {
		override fun dispatchTouchEvent(event: MotionEvent): Boolean {
			controller.onTouchEvent(event)
			if (!isHidden(activity)) return delegate.dispatchTouchEvent(event)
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
