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

package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Test

class WipeGateTest {
	// Lets a wipe throw without failing the test. In the app the throw still reaches the crash handler;
	// the gate is given back before it leaves the coroutine.
	private val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })

	private fun WipeGate.runWipe(
		dryRun: Boolean,
		wipe: suspend () -> Unit = {},
	) = runBlocking { launchWipe(scope, dryRun, Dispatchers.Unconfined, wipe).join() }

	@Test
	fun `a second wipe cannot start while one runs`() {
		val gate = WipeGate()
		assertThat(gate.tryStart()).isTrue()
		assertThat(gate.tryStart()).isFalse()
	}

	@Test
	fun `a dry run that ended lets another start`() {
		val gate = WipeGate()
		gate.tryStart()
		gate.runWipe(dryRun = true)
		assertThat(gate.tryStart()).isTrue()
	}

	@Test
	fun `a dry run that failed lets another start`() {
		val gate = WipeGate()
		gate.tryStart()
		gate.runWipe(dryRun = true) { error("disk full") }
		assertThat(gate.tryStart()).isTrue()
	}

	@Test
	fun `a real wipe keeps the gate shut after it ends`() {
		val gate = WipeGate()
		gate.tryStart()
		gate.runWipe(dryRun = false)
		assertThat(gate.tryStart()).isFalse()
	}
}
