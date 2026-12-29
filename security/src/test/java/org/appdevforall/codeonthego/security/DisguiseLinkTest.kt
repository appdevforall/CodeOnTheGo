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
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DisguiseLinkTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val originalBind = DisguiseLink.bindService
	private val binds = mutableListOf<ServiceConnection>()
	private var bindWorks = true

	@Before
	fun fake() {
		DisguiseLink.bindService = { _, connection ->
			binds += connection
			bindWorks
		}
	}

	@After
	fun restore() {
		DisguiseLink.update(context, state(hide = false, wipe = false))
		DisguiseLink.bindService = originalBind
	}

	private fun state(
		hide: Boolean,
		wipe: Boolean,
		unreadable: Boolean = false,
	) = object : HideState {
		override val armed: Boolean get() = if (unreadable) error("settings went away") else hide
		override val wipeArmed = wipe
		override var hidden = false

		override fun neutralized(context: Context) = false
	}

	@Test
	fun `the game's process is loaded once while either feature is on, and let go once both are off`() {
		DisguiseLink.update(context, state(hide = true, wipe = false))
		DisguiseLink.update(context, state(hide = true, wipe = true))
		DisguiseLink.update(context, state(hide = false, wipe = true))

		assertThat(binds).hasSize(1)
		assertThat(DisguiseLink.bound).isTrue()

		DisguiseLink.update(context, state(hide = false, wipe = false))

		assertThat(DisguiseLink.bound).isFalse()
	}

	@Test
	fun `settings that can't be read load it`() {
		DisguiseLink.update(context, state(hide = false, wipe = false, unreadable = true))

		assertThat(DisguiseLink.bound).isTrue()
	}

	@Test
	fun `a bind that fails is released, and tried again on the next update`() {
		bindWorks = false
		DisguiseLink.update(context, state(hide = true, wipe = false))
		assertThat(DisguiseLink.bound).isFalse()
		// Released, which Android needs whatever the bind returned.
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).containsExactly(binds.single())

		bindWorks = true
		DisguiseLink.update(context, state(hide = true, wipe = false))

		assertThat(DisguiseLink.bound).isTrue()
	}

	@Test
	fun `a binding Android gave up is replaced on the next update`() {
		DisguiseLink.update(context, state(hide = true, wipe = false))
		val old = binds.single()
		old.onBindingDied(ComponentName(context, DisguiseService::class.java))

		DisguiseLink.update(context, state(hide = true, wipe = false))

		assertThat(binds).hasSize(2)
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).contains(old)
		assertThat(DisguiseLink.bound).isTrue()
	}

	// This module's tests run at Android 9 otherwise, which has no such flag.
	@Config(sdk = [Build.VERSION_CODES.Q])
	@Test
	fun `it binds the game's process below the IDE, not at the IDE's priority`() {
		var flags = 0
		val app =
			object : ContextWrapper(context) {
				override fun bindService(
					service: Intent,
					conn: ServiceConnection,
					bindFlags: Int,
				): Boolean {
					flags = bindFlags
					return true
				}
			}
		val connection =
			object : ServiceConnection {
				override fun onServiceConnected(
					name: ComponentName?,
					service: IBinder?,
				) = Unit

				override fun onServiceDisconnected(name: ComponentName?) = Unit
			}

		originalBind(app, connection)

		assertThat(flags and Context.BIND_AUTO_CREATE).isNotEqualTo(0)
		assertThat(flags and Context.BIND_NOT_PERCEPTIBLE).isNotEqualTo(0)
		assertThat(flags and Context.BIND_IMPORTANT).isEqualTo(0)
		// Android 9 has no such flag.
		assertThat(DisguiseLink.flags(Build.VERSION_CODES.P)).isEqualTo(Context.BIND_AUTO_CREATE)
	}

	@Test
	fun `the process it loads is the game's, which the kill spares and nothing switches off`() {
		val process =
			context.packageManager.getServiceInfo(ComponentName(context, DisguiseService::class.java), 0).processName

		assertThat(DisguiseProcess.runsIn(process, context)).isTrue()
	}
}
