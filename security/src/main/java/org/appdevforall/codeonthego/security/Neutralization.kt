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

import android.content.Context
import androidx.core.os.UserManagerCompat
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/**
 * Whether Instant Wipe (ADFA-6510) has neutralized this install, checked off the main thread and kept
 * for the process (ADFA-7585). [InstantHide.redirectIfHidden] asks each time an activity is created or
 * resumed, and the check stats the two [NeutralizationMarker] files and reads which launcher aliases
 * are enabled.
 *
 * The answer can turn true while the process runs only through a wipe, which reports it with
 * [markNeutralized]. Clearing app data, the other way to change what the check reads, ends the process.
 * The check runs again after the user unlocks the phone if it first ran before (Direct Boot). A check
 * that fails is not run again in the process, and counts as neutralized: an error hides. Whether a
 * feature is on can't decide it, since a wipe and a data clear both leave them off.
 */
object Neutralization {
	/** The check itself. A test replaces it. */
	internal var check: (Context) -> Boolean = { context ->
		NeutralizationMarker.isWiped(context) ||
			NeutralizationMarker.isTampered(context)
	}

	/** Whether the user has unlocked the phone since it started. A test replaces it. */
	internal var userUnlocked: (Context) -> Boolean = { UserManagerCompat.isUserUnlocked(it) }

	private class Answer(
		val app: Context,
		val unlocked: Boolean,
		check: (Context) -> Boolean,
	) {
		val task = FutureTask { check(app) }
	}

	@Volatile private var answer: Answer? = null

	// One field, never replaced with an answer, so a wipe can't be lost when a check is redone.
	@Volatile private var wipedIn: Context? = null

	/** Starts the check on a thread of its own. The Application calls this as it starts. */
	fun prefetch(context: Context) {
		answerFor(context)
	}

	/**
	 * Waits for the check while it is still running, so an IDE screen never shows on a neutralized
	 * install because the answer wasn't ready yet.
	 */
	fun isNeutralized(context: Context): Boolean {
		val app = appOf(context)
		if (wipedIn === app) return true
		val answer = answerFor(app)
		return try {
			answer.task.getUninterruptibly() || wipedIn === app
		} catch (_: ExecutionException) {
			// An error hides: a lockout is the safer failure.
			true
		}
	}

	/**
	 * Whether the install is known to be wiped: a wipe has started in this process, or the check found
	 * the markers. Unlike [isNeutralized], a check that failed answers no: for a caller about to wipe, as
	 * the game's gesture is, a no wipes, and an error must wipe.
	 */
	fun isKnownWiped(context: Context): Boolean {
		val app = appOf(context)
		if (wipedIn === app) return true
		return runCatching { answerFor(app).task.getUninterruptibly() }.getOrDefault(false) || wipedIn === app
	}

	/**
	 * A real wipe has started in this process. The install counts as neutralized from now on: before
	 * the wipe writes its markers, and after it clears the hidden flag.
	 */
	fun markNeutralized(context: Context) {
		wipedIn = appOf(context)
	}

	private fun appOf(context: Context): Context = context.applicationContext ?: context

	// Kept per Application, which is one per process; a Robolectric test gets a new one. A process can
	// start before the user unlocks the phone (Direct Boot), when neither the markers nor the
	// preferences can be read, so an answer found then is checked again once the user has unlocked.
	private fun answerFor(context: Context): Answer {
		val app = appOf(context)
		answer?.let { if (it.app === app && (it.unlocked || !userUnlocked(app))) return it }
		synchronized(this) {
			val current = answer?.takeIf { it.app === app }
			val unlocked = userUnlocked(app)
			if (current != null && (current.unlocked || !unlocked)) return current
			val fresh = Answer(app, unlocked, check)
			answer = fresh
			Thread(fresh.task, "NeutralizationCheck").apply { isDaemon = true }.start()
			return fresh
		}
	}

	private fun <T> FutureTask<T>.getUninterruptibly(): T {
		var interrupted = false
		try {
			while (true) {
				try {
					return get()
				} catch (ignored: InterruptedException) {
					interrupted = true
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
	}
}
