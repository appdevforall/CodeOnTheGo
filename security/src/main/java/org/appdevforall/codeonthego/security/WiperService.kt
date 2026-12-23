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

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import kotlin.system.exitProcess

/**
 * The wiper, loaded before it is needed (ADFA-6510): a process of its own, `:wiper`, that waits while
 * Instant Wipe is on, so the wipe does not depend on a process starting at the moment it is asked for.
 *
 * The IDE binds it as it starts with Instant Wipe on and as Instant Wipe is turned on ([WiperLink.bind]);
 * the bind starts this process, which reads nothing and waits. The circle sends [WIPE] over the binding
 * ([WiperLink.wipe]), after the install is marked wiped and the game started: [Wiper] then ends every
 * other process of the app but the game's, and wipes. The game binds it too, for the wipe
 * ([WiperLink.bindForWipe]): that keeps this process at the game's priority while the game is on screen,
 * and Android starts it again should it die. [WipeJob] keeps it running once the game leaves the screen.
 *
 * Turning Instant Wipe off unbinds it ([WiperLink.unbind]), and so does the IDE's process ending: with no
 * wipe started and none asked for, this process ends.
 */
class WiperService : Service() {
	private val messenger by lazy {
		Messenger(
			Handler(Looper.getMainLooper()) { message ->
				if (message.what == WIPE) begin()
				true
			},
		)
	}

	override fun onBind(intent: Intent?): IBinder {
		// A wiped install's markers ask for the wipe too, should the IDE's message have been lost with it.
		if (intent?.action == ACTION_WIPE || wiped(this)) begin()
		return messenger.binder
	}

	override fun onUnbind(intent: Intent?): Boolean {
		when {
			wiped(this) -> begin()

			// Instant Wipe turned off, or the IDE ended: nothing is left to wait for.
			!Wiper.started.get() -> exit()
		}
		return false
	}

	private fun begin() {
		val app = applicationContext
		runCatching { Wiper.start(app, dryRun = false) }
		runCatching { keepRunning(app) }
	}

	companion object {
		/** The message that starts the wipe. */
		const val WIPE = 1

		/** The IDE's binding, which only waits; the game's, for the wipe. Distinct, so each reaches [onBind]. */
		internal const val ACTION_WAIT = "org.appdevforall.codeonthego.security.action.WAIT"
		internal const val ACTION_WIPE = "org.appdevforall.codeonthego.security.action.WIPE"

		/** Whether the install is marked wiped. A test replaces it. */
		internal var wiped: (Context) -> Boolean = { runCatching { NeutralizationMarker.isWiped(it) }.getOrDefault(false) }

		/** Schedules [WipeJob]. A test replaces it. */
		internal var keepRunning: (Context) -> Unit = { WipeJob.schedule(it) }

		/** Ends this process. A test replaces it. */
		internal var exit: () -> Unit = { exitProcess(0) }

		internal fun intent(
			context: Context,
			action: String,
		): Intent = Intent(context, WiperService::class.java).setAction(action)
	}
}
