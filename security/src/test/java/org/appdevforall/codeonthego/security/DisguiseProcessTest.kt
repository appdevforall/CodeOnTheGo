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
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class DisguiseProcessTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val disguiseProcess = context.packageName + ":disguise"

	private val originalName = DisguiseProcess.processName
	private val originalKillIde = DisguiseProcess.killIde
	private val originalExit = DisguiseProcess.exit
	private val originalHidden = DisguiseProcess.hidden
	private val originalKillThis = DisguiseProcess.killThis

	// One entry per time the IDE was ended; the end runs on a thread of its own.
	private val ends = LinkedBlockingQueue<Unit>()
	private var exits = 0

	@Before
	fun fake() {
		DisguiseProcess.killIde = { _, _ -> ends.put(Unit) }
		DisguiseProcess.exit = { exits++ }
	}

	@After
	fun restore() {
		DisguiseProcess.processName = originalName
		DisguiseProcess.killIde = originalKillIde
		DisguiseProcess.exit = originalExit
		DisguiseProcess.hidden = originalHidden
		DisguiseProcess.killThis = originalKillThis
	}

	// What the end from the IDE's own process did, in order, once its thread has ended.
	private fun endHere(saved: Boolean = true): List<String> {
		val steps = CopyOnWriteArrayList<String>()
		// A real kill whose keepGoing is false stops before its first process.
		DisguiseProcess.killIde = { _, keepGoing -> if (keepGoing()) steps += "others" }
		DisguiseProcess.killThis = { steps += "this" }
		val before = Thread.getAllStackTraces().keys
		DisguiseProcess.endIdeHere(context, saved)
		(Thread.getAllStackTraces().keys - before).filter { it.name == "EndIde" }.forEach { it.join(5_000) }
		return steps
	}

	private fun inProcess(name: String) {
		DisguiseProcess.processName = { name }
	}

	private fun awaitEnd() = assertThat(ends.poll(5, TimeUnit.SECONDS)).isNotNull()

	@Test
	fun `the disguise runs in a process of its own`() {
		val info = context.packageManager.getActivityInfo(ComponentName(context, CryptogramActivity::class.java), 0)

		assertThat(info.processName).isEqualTo(disguiseProcess)
	}

	@Test
	fun `only the disguise's process is the disguise's`() {
		inProcess(disguiseProcess)
		assertThat(DisguiseProcess.isCurrent(context)).isTrue()

		inProcess(context.packageName)
		assertThat(DisguiseProcess.isCurrent(context)).isFalse()
	}

	@Test
	fun `the disguise ends the IDE each time it comes to the front`() {
		inProcess(disguiseProcess)

		val disguise = Robolectric.buildActivity(CryptogramActivity::class.java).setup()
		awaitEnd()

		disguise.pause().resume()
		awaitEnd()
	}

	@Test
	fun `once the IDE is ended, nothing can start it again while the disguise is up`() {
		val receiver = ComponentName(context, "org.example.BootReceiver")
		shadowOf(context.packageManager).addOrUpdateReceiver(
			ActivityInfo().apply {
				name = receiver.className
				packageName = context.packageName
				processName = context.packageName
				applicationInfo = context.applicationInfo
			},
		)
		DisguiseProcess.hidden = { true }
		inProcess(disguiseProcess)

		Robolectric.buildActivity(CryptogramActivity::class.java).setup()
		awaitEnd()

		val deadline = System.currentTimeMillis() + 5_000
		while (context.packageManager.getComponentEnabledSetting(receiver) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
			System.currentTimeMillis() < deadline
		) {
			Thread.sleep(10)
		}
		assertThat(context.packageManager.getComponentEnabledSetting(receiver))
			.isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
	}

	@Test
	fun `a hide whose disguise Android refused ends the IDE's other processes, then its own`() {
		inProcess(context.packageName)
		DisguiseProcess.hidden = { true }

		assertThat(endHere()).containsExactly("others", "this").inOrder()
	}

	@Test
	fun `the IDE's process stays if the user left the disguise meanwhile`() {
		inProcess(context.packageName)
		DisguiseProcess.hidden = { false }

		assertThat(endHere()).doesNotContain("this")
	}

	@Test
	fun `a hide whose flag wasn't saved ends the IDE though the flag reads as no hide`() {
		inProcess(context.packageName)
		DisguiseProcess.hidden = { false }

		assertThat(endHere(saved = false)).containsExactly("others", "this").inOrder()
	}

	@Test
	fun `the disguise's own process is never ended this way`() {
		inProcess(disguiseProcess)
		DisguiseProcess.hidden = { true }

		assertThat(endHere()).isEmpty()
	}

	@Test
	fun `nothing is ended from the IDE's own process`() {
		inProcess(context.packageName)

		Robolectric.buildActivity(CryptogramActivity::class.java).setup()

		// endIde returns before it starts its thread outside the disguise's process.
		assertThat(ends).isEmpty()
	}

	@Test
	fun `the exit ends the disguise's process, and no other`() {
		inProcess(disguiseProcess)
		DisguiseProcess.endAfterExit(context)
		assertThat(exits).isEqualTo(1)

		inProcess(context.packageName)
		DisguiseProcess.endAfterExit(context)
		assertThat(exits).isEqualTo(1)
	}
}
