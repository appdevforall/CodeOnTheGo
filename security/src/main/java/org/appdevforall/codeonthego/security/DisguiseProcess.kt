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

import android.app.Application
import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.core.app.NotificationManagerCompat
import kotlin.system.exitProcess

/**
 * The disguise's own process (ADFA-40): [CryptogramActivity] runs in `:disguise`, apart from the IDE,
 * and ends the IDE whenever it comes to the front. Nothing the IDE was doing gets the chance to save,
 * clean up, or show anything over the disguise: a build, a Git job, the terminal and unsaved edits all
 * end with it. The exit gesture starts the IDE fresh.
 */
object DisguiseProcess {
	private const val SUFFIX = ":disguise"

	/** The wiper's process ([WiperService]), which, like this one, runs nothing of the IDE. */
	private const val WIPER = ":wiper"

	/** This process's name. A test replaces it. */
	internal var processName: () -> String? = { Application.getProcessName() }

	/** Whether this is the disguise's process. The Application asks, to start nothing of the IDE in it. */
	fun isCurrent(context: Context): Boolean = runsIn(processName(), context)

	/** Whether [process], a component's process name, is the disguise's. */
	internal fun runsIn(
		process: String?,
		context: Context,
	): Boolean = process == context.packageName + SUFFIX

	/** Whether this is the disguise's process or the wiper's. The Application asks, to start nothing of the IDE in either. */
	fun isApart(context: Context): Boolean = runsApart(processName(), context.packageName)

	/**
	 * Whether [process] is the disguise's or the wiper's: no kill ends them but their own, and nothing
	 * switches their components off.
	 */
	internal fun runsApart(
		process: String?,
		packageName: String,
	): Boolean = process == packageName + SUFFIX || process == packageName + WIPER

	/**
	 * Kills the IDE's processes and clears what they posted, stopping once `keepGoing` is false: the
	 * disguise has ended meanwhile, and the exit gesture starts the IDE. A test replaces it.
	 */
	internal var killIde: (Context, keepGoing: () -> Boolean) -> Unit = { context, keepGoing ->
		AppProcessKiller.killOthers(context, keepGoing)
		// What the IDE posted outlives it; a foreground service's notification goes with its service.
		NotificationManagerCompat.from(context).cancelAll()
	}

	/**
	 * Whether the disguise is still up: hidden, or wiped for good, whose settings, the hidden flag among
	 * them, the wipe deleted. A test replaces it. A check that fails says it is.
	 */
	internal var hidden: (Context) -> Boolean = { runCatching { InstantHide.isHidden(it) }.getOrDefault(true) }

	/**
	 * Ends the IDE, on a thread of its own: the kill waits for the processes to exit. Only in the
	 * disguise's process, the one place the IDE is not running. Then switches off what could start the
	 * IDE's process again while the disguise is up.
	 */
	fun endIde(context: Context) {
		if (!isCurrent(context)) return
		val app = context.applicationContext
		Thread({
			runCatching { killIde(app) { hidden(app) } }
			IdeComponents.switchOff(app) { hidden(app) }
		}, "EndIde").start()
	}

	/**
	 * Ends the IDE from its own process, for a hide whose disguise Android would not start: it starts no
	 * activity for an app with none on screen, as when the screen goes off. Kills the IDE's other
	 * processes and switches off what could start it again, as [endIde] does, then ends this process.
	 */
	fun endIdeHere(
		context: Context,
		saved: Boolean = true,
	) {
		if (isApart(context)) return
		val app = context.applicationContext
		// A hidden flag that wasn't saved reads as no hide, so it can't tell this hide from one the user has
		// left: the end then goes through whatever it reads.
		val stillHidden: () -> Boolean = if (saved) ({ hidden(app) }) else ({ true })
		Thread({
			runCatching { killIde(app, stillHidden) }
			runCatching { IdeComponents.switchOff(app, stillHidden) }
			if (stillHidden()) killThis()
		}, "EndIde").start()
	}

	/**
	 * Ends this process, SIGKILL rather than [exit], without a line in logcat. Only on Android: the same
	 * call on a computer, in a test, would end the test's own process. A test replaces it.
	 */
	internal var killThis: () -> Unit = {
		if (AppProcessKiller.onAndroid) Os.kill(Process.myPid(), OsConstants.SIGKILL)
	}

	/** Ends this process. A test replaces it. */
	internal var exit: () -> Unit = { exitProcess(0) }

	/**
	 * Ends the disguise's process once the exit gesture has started the IDE, so the next hide shows the game
	 * in a fresh one, which the IDE loads again ([DisguiseLink]) and which keeps nothing this one worked out
	 * once for its whole life ([Neutralization]).
	 */
	fun endAfterExit(context: Context) {
		if (isCurrent(context)) exit()
	}
}
