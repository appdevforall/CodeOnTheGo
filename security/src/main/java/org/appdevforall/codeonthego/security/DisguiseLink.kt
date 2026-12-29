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

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder

/** The IDE's side of [DisguiseService] (ADFA-6510): keeps the game's process loaded while either feature is on. */
object DisguiseLink {
	private class Link : ServiceConnection {
		override fun onServiceConnected(
			name: ComponentName?,
			service: IBinder?,
		) = Unit

		// The game's process died: Android starts it again and connects anew.
		override fun onServiceDisconnected(name: ComponentName?) = Unit

		// Android gave the binding up: it loads the process no more.
		@Volatile var dead = false

		override fun onBindingDied(name: ComponentName?) {
			dead = true
		}

		override fun onNullBinding(name: ComponentName?) = onBindingDied(name)
	}

	@Volatile private var link: Link? = null

	/** Whether the IDE holds the game's process loaded. */
	val bound: Boolean get() = link != null

	/** The bind itself, with [flags]. A test replaces it. */
	internal var bindService: (Context, ServiceConnection) -> Boolean = { app, connection ->
		app.bindService(Intent(app, DisguiseService::class.java), connection, flags())
	}

	/**
	 * Keeps the game's process below the IDE, so a phone short of memory reclaims it, which only makes a
	 * hide faster, before the IDE and a build in it. Not BIND_IMPORTANT, unlike the wiper's ([WiperLink]):
	 * that holds it at the IDE's own priority. A plain bind ranks it with the IDE once the IDE leaves the
	 * screen with a project open (GradleBuildService runs in the foreground); BIND_NOT_PERCEPTIBLE holds it
	 * below the IDE there and in front, from Android 11. Android 10 applies it only while the IDE is in
	 * front, and Android 9 has no such flag.
	 */
	@SuppressLint("InlinedApi")
	internal fun flags(sdk: Int = Build.VERSION.SDK_INT): Int {
		val notPerceptible = if (sdk >= Build.VERSION_CODES.Q) Context.BIND_NOT_PERCEPTIBLE else 0
		return Context.BIND_AUTO_CREATE or notPerceptible
	}

	/**
	 * Loads the game's process while Instant Hide or Instant Wipe is on, and lets it go once both are off:
	 * the IDE calls it as it starts and as either feature is turned on or off. A setting that can't be read
	 * counts as on. A binding Android gave up is replaced.
	 */
	fun update(context: Context): Unit = update(context, InstantHide.state)

	/** [update] read from [state]. */
	internal fun update(
		context: Context,
		state: HideState,
	) {
		if (runCatching { state.armed || state.wipeArmed }.getOrDefault(true)) bind(context) else unbind(context)
	}

	private fun bind(context: Context): Unit =
		synchronized(this) {
			if (link?.dead == false) return
			val app = context.applicationContext
			// Android keeps a binding it gave up until it is unbound.
			link?.let { old -> runCatching { app.unbindService(old) } }
			link = null
			val next = Link()
			if (runCatching { bindService(app, next) }.getOrDefault(false)) {
				link = next
			} else {
				// Android keeps a connection whose bind failed, or threw, until it is unbound.
				runCatching { app.unbindService(next) }
			}
		}

	private fun unbind(context: Context): Unit =
		synchronized(this) {
			val current = link ?: return
			link = null
			runCatching { context.applicationContext.unbindService(current) }
		}
}
