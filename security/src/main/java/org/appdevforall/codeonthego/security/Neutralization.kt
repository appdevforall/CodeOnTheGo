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
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import org.appdevforall.codeonthego.resources.R as ResR

/**
 * Whether Instant Wipe (ADFA-6510) has neutralized this install, checked once per process and off the
 * main thread (ADFA-7585). [InstantHide.redirectIfHidden] asks each time an activity is created or
 * resumed, and the check stats the two [NeutralizationMarker] files and looks up the launcher label.
 *
 * The answer can turn true while the process runs only through a wipe, which reports it with
 * [markNeutralized]. Clearing app data, the other way to change what the check reads, ends the process.
 */
object Neutralization {
	/** The check itself. A test replaces it. */
	internal var check: (Context) -> Boolean = { context ->
		NeutralizationMarker.isWiped(context) ||
			NeutralizationMarker.isTampered(context, context.getString(ResR.string.stealth_app_name))
	}

	private class Answer(
		val app: Context,
		val task: FutureTask<Boolean>,
	) {
		@Volatile var wipedHere = false
	}

	@Volatile private var answer: Answer? = null

	/** Starts the check on a thread of its own. The Application calls this as it starts. */
	fun prefetch(context: Context) {
		answerFor(context)
	}

	/**
	 * Waits for the check while it is still running, so an IDE screen never shows on a neutralized
	 * install because the answer wasn't ready yet.
	 */
	fun isNeutralized(context: Context): Boolean {
		val answer = answerFor(context)
		if (answer.wipedHere) return true
		return try {
			answer.task.get()
		} catch (e: ExecutionException) {
			throw e.cause ?: e
		}
	}

	/**
	 * A real wipe has started in this process. The install counts as neutralized from now on: before
	 * the wipe writes its markers, and after it clears the hidden flag.
	 */
	fun markNeutralized(context: Context) {
		answerFor(context).wipedHere = true
	}

	// Kept per Application, which is one per process. A Robolectric test gets a new one, so it checks again.
	private fun answerFor(context: Context): Answer {
		val app = context.applicationContext ?: context
		answer?.takeIf { it.app === app }?.let { return it }
		return synchronized(this) {
			answer?.takeIf { it.app === app } ?: run {
				val check = check
				Answer(app, FutureTask { check(app) }).also {
					answer = it
					Thread(it.task, "NeutralizationCheck").start()
				}
			}
		}
	}
}
