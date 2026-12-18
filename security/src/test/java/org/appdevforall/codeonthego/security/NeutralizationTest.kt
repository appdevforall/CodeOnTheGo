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

	@After
	fun restore() {
		Neutralization.check = realCheck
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
	fun `a wiped install found at start sends the first screen to the disguise`() {
		writeMarker()
		InstantHide.state =
			object : HideState {
				override val armed = false
				override val wipeArmed = false
				override var hidden = false

				override fun neutralized(context: Context) = Neutralization.isNeutralized(context)
			}
		InstantHide.register(app) {}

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
