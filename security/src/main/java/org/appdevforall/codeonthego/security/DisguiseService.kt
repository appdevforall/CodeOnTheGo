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
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * The game's process, loaded before it is needed (ADFA-6510): the IDE binds this while Instant Hide or
 * Instant Wipe is on ([DisguiseLink]), which starts `:disguise`, and it waits there. A hide or a wipe then
 * shows the game in a process already running under its own name: a hide does not wait for one to start,
 * and no process of the game's is being born while the wiper kills every process of the app but the
 * game's and its own ([AppProcessKiller]). The game reads again the settings the IDE changed since this
 * process started (SecurityPreferences).
 *
 * The binding ends as the game ends the IDE, with the game on screen in this process, so ending the
 * binding never ends the process. With both features turned off, it stays, empty, until Android reclaims
 * it, as it does any cached process.
 */
class DisguiseService : Service() {
	private val binder = Binder()

	override fun onBind(intent: Intent?): IBinder = binder
}
