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
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs Instant Wipe (ADFA-6510) behind the game, in the wiper's own process ([WiperService]), loaded while
 * Instant Wipe is on, or in the disguise's ([DisguiseProcess]) when the wiper cannot be reached. Before it
 * deletes anything it SIGKILLs every other process of the app, the IDE's included, and until it ends it
 * kills any that starts again (a service Android restarts, the stealth icon tapped): nothing of the IDE
 * gets to save, clean up or write behind it, so one pass is enough. The game's process and the wiper's
 * spare each other ([AppProcessKiller]).
 *
 * The IDE's circle asks the loaded wiper. The disguise, started for the wipe ([intent]) and each time it
 * starts on a wiped install ([NeutralizationMarker]), asks it too: a wipe cut short, by the game swiped
 * away or the phone turned off, is then finished the next time the app is opened. [WipeJob] keeps it
 * running once the game leaves the screen, and finishes it after a restart though nobody opens the app.
 */
object Wiper {
	private const val TAG = "Wiper"
	private const val EXTRA_WIPE = "org.appdevforall.codeonthego.security.extra.WIPE"
	private const val EXTRA_DRY_RUN = "org.appdevforall.codeonthego.security.extra.WIPE_DRY_RUN"
	private const val REAP_EVERY_MS = 50L

	// One real wipe per process. A dry run takes no turn, so QA can run several.
	internal val started = AtomicBoolean(false)

	// Counted down as this process's real wipe ends. A test replaces it with a new one.
	@Volatile internal var ended = CountDownLatch(1)

	/** Starts the disguise with a new puzzle, and the wipe behind it. */
	fun intent(
		context: Context,
		dryRun: Boolean,
	): Intent = InstantHide.newDisguiseIntent(context).putExtra(EXTRA_WIPE, true).putExtra(EXTRA_DRY_RUN, dryRun)

	/** What runs the wipe. A test replaces it. */
	internal var run: (app: Context, dryRun: Boolean) -> Unit = { app, dryRun -> wipe(app, dryRun) }

	/** Whether the install is marked wiped. A test replaces it. */
	internal var wiped: (Context) -> Boolean = NeutralizationMarker::isWiped

	/**
	 * Called by the disguise as it is created, in the disguise's process only, when its intent asks or the
	 * install is marked wiped: hands a real wipe to the wiper's process, and wipes on a thread of its own
	 * when that does not answer, and for a dry run.
	 */
	fun startIfAsked(activity: Activity) {
		if (!DisguiseProcess.isCurrent(activity)) return
		val intent = activity.intent
		val asked = intent?.getBooleanExtra(EXTRA_WIPE, false) == true
		val dryRun = asked && intent.getBooleanExtra(EXTRA_DRY_RUN, false)
		val app = activity.applicationContext
		Thread({
			if (asked || wiped(app)) {
				// Known here from now on, whichever process wipes: a second circle in the game must not write
				// back the settings this process read before the wipe deleted them (AppWipeService.trigger).
				if (!dryRun) Neutralization.markNeutralized(app)
				if (!dryRun && runCatching { handOff(app) }.getOrDefault(false)) return@Thread
				start(app, dryRun)
				if (!dryRun) keepRunning(app)
			}
		}, "WipeCheck").start()
	}

	/** Hands a real wipe to the wiper's process; returns whether it took it. A test replaces it. */
	internal var handOff: (Context) -> Boolean = { WiperLink.bindForWipe(it) }

	/** Schedules [WipeJob], which keeps the wipe running. A test replaces it. */
	internal var keepRunning: (Context) -> Unit = { WipeJob.schedule(it) }

	/** Makes the wipe's thread. A test replaces it. */
	internal var newThread: (Runnable) -> Thread = { Thread(it, "Wipe") }

	/**
	 * Starts the wipe on a thread of its own, unless a real one has already started in this process. A
	 * thread that can't be made, as when memory runs out, does not stop it: it runs on the caller's.
	 */
	fun start(
		app: Context,
		dryRun: Boolean,
	) {
		if (!dryRun && !started.compareAndSet(false, true)) return
		val end = if (dryRun) null else ended
		val wipe =
			Runnable {
				try {
					run(app, dryRun)
				} finally {
					end?.countDown()
				}
			}
		if (runCatching { newThread(wipe).start() }.isFailure) wipe.run()
	}

	/** Waits for this process's real wipe to end; returns at once if none has started. */
	internal fun awaitEnd() {
		if (started.get()) ended.await()
	}

	private fun wipe(
		app: Context,
		dryRun: Boolean,
	) {
		val service = (app as? WipeServiceProvider)?.wipeService ?: return
		// A real wipe logs nothing: a line in logcat would tell whoever holds the phone.
		// A failure here ends the wipe, not the process: the game stays up.
		val result =
			runCatching { runWipe(dryRun, { AppProcessKiller.killOthers(app) }, service::plan) { if (dryRun) Log.w(TAG, it) } }
				.getOrNull() ?: return
		if (!dryRun) WipeJob.cancel(app)
		if (dryRun) {
			// Advisory in dry-run only (QA). A real wipe shows nothing: a toast over the disguise would
			// announce the wipe to anyone watching.
			Handler(Looper.getMainLooper()).post {
				Toast
					.makeText(app, "Instant Wipe dry run: ${result.enumeratedTargets.size} target(s), nothing deleted", Toast.LENGTH_LONG)
					.show()
			}
		}
	}

	/**
	 * Kills the other processes, then wipes [plan] while a thread goes on killing any that starts again,
	 * until the wipe returns.
	 */
	internal fun runWipe(
		dryRun: Boolean,
		killOthers: () -> Unit,
		plan: () -> WipePlan,
		reapEveryMs: Long = REAP_EVERY_MS,
		startThread: (Thread) -> Unit = Thread::start,
		log: (String) -> Unit,
	): WipeResult {
		runCatching(killOthers)
		// A reaper that can't start, as when memory runs out, leaves only the kill above: the wipe still runs.
		val reaper = Reaper(killOthers, reapEveryMs).also { runCatching { startThread(it) } }
		try {
			return WipeManager.wipe(plan(), dryRun, log)
		} finally {
			reaper.finish()
		}
	}

	private class Reaper(
		private val killOthers: () -> Unit,
		private val everyMs: Long,
	) : Thread("Reaper") {
		@Volatile private var done = false

		init {
			isDaemon = true
		}

		override fun run() {
			while (!done) {
				runCatching(killOthers)
				runCatching { sleep(everyMs) }
			}
		}

		fun finish() {
			done = true
		}
	}
}
