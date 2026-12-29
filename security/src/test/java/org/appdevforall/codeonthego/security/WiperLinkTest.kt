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
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class WiperLinkTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val originalBind = WiperLink.bindService

	// Each bind: its action and its connection.
	private val binds = mutableListOf<Pair<String, ServiceConnection>>()
	private var bindWorks = true
	private var connectAtOnce = false
	private val messages = mutableListOf<Int>()
	private val wiper =
		Messenger(
			Handler(Looper.getMainLooper()) {
				messages += it.what
				true
			},
		)

	@Before
	fun fake() {
		WiperLink.bindService = { _, action, connection ->
			binds += action to connection
			if (connectAtOnce) connection.onServiceConnected(ComponentName(context, WiperService::class.java), wiper.binder)
			bindWorks
		}
	}

	@After
	fun restore() {
		WiperLink.unbind(context)
		WiperLink.unbindGame(context)
		WiperLink.bindService = originalBind
	}

	private fun connect(connection: ServiceConnection) =
		connection.onServiceConnected(ComponentName(context, WiperService::class.java), wiper.binder)

	@Test
	fun `the IDE binds the wiper once, to wait, and unbinding lets it go`() {
		WiperLink.bind(context)
		WiperLink.bind(context)

		assertThat(binds.map { it.first }).containsExactly(WiperService.ACTION_WAIT)
		assertThat(WiperLink.bound).isTrue()

		WiperLink.unbind(context)

		assertThat(WiperLink.bound).isFalse()
	}

	@Test
	fun `a bind that fails is released, and tried again on the next`() {
		bindWorks = false
		WiperLink.bind(context)
		assertThat(WiperLink.bound).isFalse()
		// Released, which Android needs whatever the bind returned.
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).containsExactly(binds.single().second)

		bindWorks = true
		WiperLink.bind(context)

		assertThat(binds).hasSize(2)
		assertThat(WiperLink.bound).isTrue()
	}

	@Test
	fun `a binding Android gave up is replaced when the IDE binds again`() {
		WiperLink.bind(context)
		val old = binds.single().second
		connect(old)
		old.onBindingDied(ComponentName(context, WiperService::class.java))
		assertThat(WiperLink.wipe()).isFalse()

		WiperLink.bind(context)

		assertThat(binds).hasSize(2)
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).contains(old)
		connect(binds.last().second)
		assertThat(WiperLink.wipe()).isTrue()
	}

	@Test
	fun `the circle's message reaches a connected wiper, and says it could not otherwise`() {
		assertThat(WiperLink.wipe()).isFalse()
		WiperLink.bind(context)
		// Bound, not yet connected.
		assertThat(WiperLink.wipe()).isFalse()

		connect(binds.single().second)

		assertThat(WiperLink.wipe()).isTrue()
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(messages).containsExactly(WiperService.WIPE)
	}

	@Test
	fun `a wiper whose process died takes no message until it is connected again`() {
		WiperLink.bind(context)
		val connection = binds.single().second
		connect(connection)

		connection.onServiceDisconnected(ComponentName(context, WiperService::class.java))

		assertThat(WiperLink.wipe()).isFalse()
		connect(connection)
		assertThat(WiperLink.wipe()).isTrue()
	}

	@Test
	fun `the game's hand-off binds for the wipe and says the wiper answered`() {
		connectAtOnce = true
		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isTrue()
		assertThat(binds.single().first).isEqualTo(WiperService.ACTION_WIPE)
	}

	@Test
	fun `the game's hand-off says when the wiper does not answer in time`() {
		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isFalse()
	}

	@Test
	fun `the game's hand-off whose bind fails says so and is released`() {
		bindWorks = false
		connectAtOnce = true
		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isFalse()
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).containsExactly(binds.single().second)
	}

	@Test
	fun `a game created again reuses its binding rather than adding one`() {
		connectAtOnce = true
		WiperLink.bindForWipe(context, waitMs = 100)

		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isTrue()
		assertThat(binds).hasSize(1)
	}

	@Test
	fun `a game created again while its wiper is gone says it does not answer`() {
		connectAtOnce = true
		WiperLink.bindForWipe(context, waitMs = 100)
		binds.single().second.onServiceDisconnected(ComponentName(context, WiperService::class.java))

		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isFalse()
		connect(binds.single().second)
		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isTrue()
	}

	@Test
	fun `a game created again while its wiper restarts waits for it to connect`() {
		connectAtOnce = true
		WiperLink.bindForWipe(context, waitMs = 100)
		val connection = binds.single().second
		connection.onServiceDisconnected(ComponentName(context, WiperService::class.java))
		val game = Thread.currentThread()
		// Android starts the wiper again and connects it while the game waits for it.
		val restart =
			Thread {
				val until = System.nanoTime() + 5_000_000_000L
				while (game.state != Thread.State.TIMED_WAITING && System.nanoTime() < until) Thread.yield()
				connect(connection)
			}
		restart.start()

		assertThat(WiperLink.bindForWipe(context, waitMs = 10_000)).isTrue()
		restart.join()
	}

	@Test
	fun `a game created again after Android gave up the binding binds anew`() {
		connectAtOnce = true
		WiperLink.bindForWipe(context, waitMs = 100)
		val old = binds.single().second
		old.onBindingDied(ComponentName(context, WiperService::class.java))

		assertThat(WiperLink.bindForWipe(context, waitMs = 100)).isTrue()
		assertThat(binds).hasSize(2)
		assertThat(shadowOf(RuntimeEnvironment.getApplication()).unboundServiceConnections).contains(old)
	}
}
