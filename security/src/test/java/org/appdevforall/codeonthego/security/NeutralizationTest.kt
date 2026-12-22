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

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class NeutralizationTest {
	private val app: Application = RuntimeEnvironment.getApplication()
	private val realCheck = Neutralization.check
	private val realUserUnlocked = Neutralization.userUnlocked

	@After
	fun restore() {
		Neutralization.check = realCheck
		Neutralization.userUnlocked = realUserUnlocked
		InstantHide.state = PreferencesHideState
		NeutralizationMarker.pipFile(app).delete()
		NeutralizationMarker.pip2File(app).delete()
	}

	private fun writeMarker() {
		NeutralizationMarker.pipFile(app).apply { parentFile?.mkdirs() }.createNewFile()
	}

	@Test
	fun `the markers are checked once, on a thread of their own`() {
		val threads = CopyOnWriteArrayList<Thread>()
		Neutralization.userUnlocked = { true }
		Neutralization.check = {
			threads += Thread.currentThread()
			false
		}

		Neutralization.prefetch(app)
		repeat(3) { assertThat(Neutralization.isNeutralized(app)).isFalse() }

		assertThat(threads).hasSize(1)
		assertThat(threads.single()).isNotSameInstanceAs(Thread.currentThread())
	}

	@Test
	fun `a screen that asks before the check finishes waits for its answer`() {
		val release = CountDownLatch(1)
		Neutralization.check = {
			release.await()
			true
		}
		val answer = AtomicReference<Boolean>()

		val screen = thread { answer.set(Neutralization.isNeutralized(app)) }
		screen.join(300)
		assertThat(screen.isAlive).isTrue()
		release.countDown()
		screen.join(5_000)

		assertThat(answer.get()).isTrue()
	}

	@Test
	fun `a wipe in this process counts at once, before its markers exist`() {
		Neutralization.check = { false }
		assertThat(Neutralization.isNeutralized(app)).isFalse()

		Neutralization.markNeutralized(app)

		assertThat(Neutralization.isNeutralized(app)).isTrue()
	}

	@Test
	fun `a wipe runs from its start in this process to its end, and one found on disk is not running`() {
		Neutralization.check = { true }
		assertThat(Neutralization.isNeutralized(app)).isTrue()
		assertThat(Neutralization.wipeRunningIn(app)).isFalse()

		Neutralization.markNeutralized(app)
		assertThat(Neutralization.wipeRunningIn(app)).isTrue()

		Neutralization.markWipeEnded(app)
		assertThat(Neutralization.wipeRunningIn(app)).isFalse()
		assertThat(Neutralization.isNeutralized(app)).isTrue()
	}

	@Test
	fun `an answer found before the user unlocked is checked again after`() {
		var unlocked = false
		var checks = 0
		Neutralization.userUnlocked = { unlocked }
		// Locked, the markers can't be read; unlocked, they can.
		Neutralization.check = {
			checks++
			unlocked
		}
		assertThat(Neutralization.isNeutralized(app)).isFalse()

		unlocked = true

		assertThat(Neutralization.isNeutralized(app)).isTrue()
		assertThat(Neutralization.isNeutralized(app)).isTrue()
		assertThat(checks).isEqualTo(2)
	}

	@Test
	fun `a wipe marked before the user unlocked still counts after`() {
		var unlocked = false
		Neutralization.userUnlocked = { unlocked }
		Neutralization.check = { false }
		assertThat(Neutralization.isNeutralized(app)).isFalse()
		Neutralization.markNeutralized(app)

		unlocked = true

		assertThat(Neutralization.isNeutralized(app)).isTrue()
	}

	@Test
	fun `a check that fails counts as neutralized, and keeps doing so`() {
		var calls = 0
		Neutralization.check = {
			calls++
			error("PackageManager went away")
		}

		assertThat(Neutralization.isNeutralized(app)).isTrue()
		assertThat(Neutralization.isNeutralized(app)).isTrue()
		assertThat(calls).isEqualTo(1)
	}

	@Test
	fun `a check that fails counts as neutralized with both features off, as a wipe leaves them`() {
		InstantHide.state = armedState(armed = false)
		Neutralization.check = { error("PackageManager went away") }

		assertThat(Neutralization.isNeutralized(app)).isTrue()
	}

	private fun armedState(armed: Boolean): HideState =
		object : HideState {
			override val armed = armed
			override val wipeArmed = false
			override var hidden = false

			override fun neutralized(context: Context) = false
		}

	@Test
	fun `a wipe marked while a screen waits on a check that fails still counts`() {
		val release = CountDownLatch(1)
		var calls = 0
		Neutralization.check = {
			if (++calls == 1) {
				release.await()
				error("PackageManager went away")
			}
			false
		}
		val waiting = AtomicReference<Result<Boolean>>()
		val screen = thread { waiting.set(runCatching { Neutralization.isNeutralized(app) }) }
		val deadline = System.nanoTime() + 5_000_000_000
		while (screen.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5)

		Neutralization.markNeutralized(app)
		release.countDown()
		screen.join(5_000)

		assertThat(waiting.get().getOrNull()).isTrue()
		assertThat(Neutralization.isNeutralized(app)).isTrue()
	}

	@Test
	fun `a wipe marked while a screen waits on the check counts for that screen`() {
		val release = CountDownLatch(1)
		Neutralization.check = {
			release.await()
			false
		}
		val waiting = AtomicReference<Boolean>()
		val screen = thread { waiting.set(Neutralization.isNeutralized(app)) }
		val deadline = System.nanoTime() + 5_000_000_000
		while (screen.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5)

		Neutralization.markNeutralized(app)
		release.countDown()
		screen.join(5_000)

		assertThat(waiting.get()).isTrue()
	}

	@Test
	fun `an interrupted screen still waits for the answer, and keeps its interrupt`() {
		val release = CountDownLatch(1)
		Neutralization.check = {
			release.await()
			true
		}
		Neutralization.prefetch(app)
		thread {
			Thread.sleep(200)
			release.countDown()
		}

		Thread.currentThread().interrupt()
		val neutralized = Neutralization.isNeutralized(app)

		assertThat(Thread.interrupted()).isTrue()
		assertThat(neutralized).isTrue()
	}

	@Test
	fun `a wiped install found at start sends the first screen to the disguise`() {
		writeMarker()
		InstantHide.state =
			object : HideState {
				override val armed = false
				override val wipeArmed = false
				override var hidden = false

				override fun neutralized(context: Context) = Neutralization.isNeutralized(context)
			}
		InstantHide.register(app) { _, _ -> }

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a new process checks the markers again`() {
		Neutralization.check = { false }
		assertThat(Neutralization.isNeutralized(app)).isFalse()
		writeMarker()
		Neutralization.check = realCheck

		val nextProcess =
			object : ContextWrapper(app) {
				override fun getApplicationContext(): Context = this
			}

		assertThat(Neutralization.isNeutralized(nextProcess)).isTrue()
	}
}
