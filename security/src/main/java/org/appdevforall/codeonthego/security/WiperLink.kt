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

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The IDE's and the game's side of [WiperService] (ADFA-6510). */
object WiperLink {
	// How long the game waits for the wiper to answer before it wipes in its own process.
	private const val CONNECT_WAIT_MS = 2_000L

	private class Link : ServiceConnection {
		@Volatile var messenger: Messenger? = null

		// Opens as the wiper connects; a new one closes again while it is gone.
		@Volatile var connected = CountDownLatch(1)

		// Android gave the binding up, as after the wiper kept crashing: it connects no more.
		@Volatile var dead = false

		override fun onServiceConnected(
			name: ComponentName?,
			service: IBinder?,
		) {
			messenger = service?.let(::Messenger)
			connected.countDown()
		}

		// The wiper's process died: Android starts it again and connects anew.
		override fun onServiceDisconnected(name: ComponentName?) {
			connected = CountDownLatch(1)
			messenger = null
		}

		override fun onBindingDied(name: ComponentName?) {
			dead = true
			messenger = null
			connected.countDown()
		}

		override fun onNullBinding(name: ComponentName?) = onBindingDied(name)
	}

	@Volatile private var link: Link? = null

	// The game's binding for the wipe: one per process, however often the game is created.
	@Volatile private var gameLink: Link? = null

	/** Whether the IDE holds the wiper loaded. */
	val bound: Boolean get() = link != null

	/** The bind itself. A test replaces it. */
	internal var bindService: (Context, String, ServiceConnection) -> Boolean = { app, action, connection ->
		app.bindService(WiperService.intent(app, action), connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
	}

	/**
	 * Loads the wiper: the IDE calls it as it starts with Instant Wipe on, and as Instant Wipe is turned on.
	 * A binding Android gave up is replaced.
	 */
	fun bind(context: Context): Unit =
		synchronized(this) {
			if (link?.dead == false) return
			val app = context.applicationContext
			// Android keeps a binding it gave up until it is unbound.
			link?.let { old -> runCatching { app.unbindService(old) } }
			link = null
			val next = Link()
			if (runCatching { bindService(app, WiperService.ACTION_WAIT, next) }.getOrDefault(false)) {
				link = next
			} else {
				// Android keeps a connection whose bind failed, or threw, until it is unbound.
				runCatching { app.unbindService(next) }
			}
		}

	/** Lets the wiper's process end: Instant Wipe is turned off. */
	fun unbind(context: Context): Unit =
		synchronized(this) {
			val current = link ?: return
			link = null
			runCatching { context.applicationContext.unbindService(current) }
		}

	/** Tells the loaded wiper to wipe now. Returns whether the message went. */
	fun wipe(): Boolean =
		runCatching {
			val messenger = link?.messenger ?: return false
			messenger.send(Message.obtain(null, WiperService.WIPE))
			true
		}.getOrDefault(false)

	/**
	 * The game, on a wiped install: binds the wiper for the wipe, which starts it there if it has not
	 * started, keeps that process at the game's priority while the game is on screen, and has Android start
	 * it again should it die. Returns whether the wiper answered in time; if not, the game wipes itself.
	 * The binding stays either way: a wiper that answers late wipes beside it, and the two spare each other.
	 * A game created again, as on a rotation, reuses it, unless Android gave it up, when it binds anew. A
	 * wiper that died and has not connected again does not answer.
	 */
	fun bindForWipe(
		context: Context,
		waitMs: Long = CONNECT_WAIT_MS,
	): Boolean {
		val game =
			synchronized(this) {
				gameLink?.takeUnless { it.dead } ?: run {
					val app = context.applicationContext
					// Android keeps a binding it gave up until it is unbound.
					gameLink?.let { old -> runCatching { app.unbindService(old) } }
					gameLink = null
					val next = Link()
					if (!runCatching { bindService(app, WiperService.ACTION_WIPE, next) }.getOrDefault(false)) {
						// Android keeps a connection whose bind failed, or threw, until it is unbound.
						runCatching { app.unbindService(next) }
						return false
					}
					next.also { gameLink = it }
				}
			}
		return runCatching { game.connected.await(waitMs, TimeUnit.MILLISECONDS) && game.messenger != null }.getOrDefault(false)
	}

	/** Lets the game's binding go. Only a test: the game keeps it for its process's life. */
	internal fun unbindGame(context: Context): Unit =
		synchronized(this) {
			val current = gameLink ?: return
			gameLink = null
			runCatching { context.applicationContext.unbindService(current) }
		}
}
