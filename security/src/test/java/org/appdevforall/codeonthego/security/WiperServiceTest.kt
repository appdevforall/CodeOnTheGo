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
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class WiperServiceTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	private val originalRun = Wiper.run
	private val originalWiped = WiperService.wiped
	private val originalKeepRunning = WiperService.keepRunning
	private val originalExit = WiperService.exit

	// One entry per wipe run. Wipes run on threads of their own.
	private val runs = LinkedBlockingQueue<Boolean>()
	private var kept = 0
	private var exits = 0
	private var wiped = false

	@Before
	fun fake() {
		Wiper.run = { _, dryRun -> runs.put(dryRun) }
		WiperService.wiped = { wiped }
		WiperService.keepRunning = { kept++ }
		WiperService.exit = { exits++ }
	}

	@After
	fun restore() {
		Wiper.run = originalRun
		WiperService.wiped = originalWiped
		WiperService.keepRunning = originalKeepRunning
		WiperService.exit = originalExit
		Wiper.started.set(false)
		Wiper.ended = CountDownLatch(1)
	}

	private fun service() = Robolectric.buildService(WiperService::class.java).create().get()

	private fun nextRun(): Boolean? = runs.poll(5, TimeUnit.SECONDS)

	// Long enough for a wipe that was going to start to have started.
	private fun noRun(): Boolean? = runs.poll(500, TimeUnit.MILLISECONDS)

	@Test
	fun `the IDE's binding only waits, and the circle's message starts a real wipe and the job`() {
		val service = service()
		val binder = service.onBind(WiperService.intent(context, WiperService.ACTION_WAIT))
		assertThat(noRun()).isNull()

		Messenger(binder).send(Message.obtain(null, WiperService.WIPE))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(nextRun()).isFalse()
		assertThat(kept).isEqualTo(1)
	}

	@Test
	fun `the game's binding starts the wipe`() {
		service().onBind(WiperService.intent(context, WiperService.ACTION_WIPE))

		assertThat(nextRun()).isFalse()
		assertThat(kept).isEqualTo(1)
	}

	@Test
	fun `a binding on a wiped install starts the wipe, should the circle's message have been lost`() {
		wiped = true

		service().onBind(WiperService.intent(context, WiperService.ACTION_WAIT))

		assertThat(nextRun()).isFalse()
	}

	@Test
	fun `turning Instant Wipe off, or the IDE ending, ends the waiting wiper's process`() {
		val service = service()
		val intent = WiperService.intent(context, WiperService.ACTION_WAIT)
		service.onBind(intent)

		service.onUnbind(intent)

		assertThat(exits).isEqualTo(1)
		assertThat(noRun()).isNull()
	}

	@Test
	fun `a wipe once started runs on when its bindings go`() {
		val service = service()
		val intent = WiperService.intent(context, WiperService.ACTION_WIPE)
		service.onBind(intent)
		assertThat(nextRun()).isFalse()

		service.onUnbind(intent)

		assertThat(exits).isEqualTo(0)
	}

	@Test
	fun `unbound on a wiped install, the wiper wipes rather than ends`() {
		val service = service()
		val intent = WiperService.intent(context, WiperService.ACTION_WAIT)
		service.onBind(intent)
		assertThat(noRun()).isNull()
		// The IDE marked the install wiped, then ended before its message went.
		wiped = true

		service.onUnbind(intent)

		assertThat(nextRun()).isFalse()
		assertThat(exits).isEqualTo(0)
	}

	@Test
	fun `the wiper runs one real wipe however often it is asked`() {
		val service = service()
		service.onBind(WiperService.intent(context, WiperService.ACTION_WIPE))
		val binder = service.onBind(WiperService.intent(context, WiperService.ACTION_WAIT))
		Messenger(binder).send(Message.obtain(null, WiperService.WIPE))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(nextRun()).isFalse()
		assertThat(noRun()).isNull()
	}
}
