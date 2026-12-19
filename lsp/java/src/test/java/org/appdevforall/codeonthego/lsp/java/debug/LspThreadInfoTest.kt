package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.ThreadReference
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState
import org.junit.Test

class LspThreadInfoTest {
	@Test
	fun `a running thread the debugger holds reads as suspended`() {
		assertThat(stateOf(ThreadReference.THREAD_STATUS_RUNNING, suspended = true)).isEqualTo(ThreadState.SUSPENDED)
	}

	@Test
	fun `a running thread the debugger does not hold reads as running`() {
		assertThat(stateOf(ThreadReference.THREAD_STATUS_RUNNING, suspended = false)).isEqualTo(ThreadState.RUNNING)
	}

	@Test
	fun `a held thread that is waiting reads as suspended`() {
		assertThat(stateOf(ThreadReference.THREAD_STATUS_WAIT, suspended = true)).isEqualTo(ThreadState.SUSPENDED)
	}

	@Test
	fun `a dead thread keeps its state even when held`() {
		assertThat(stateOf(ThreadReference.THREAD_STATUS_ZOMBIE, suspended = true)).isEqualTo(ThreadState.ZOMBIE)
		assertThat(stateOf(ThreadReference.THREAD_STATUS_NOT_STARTED, suspended = true)).isEqualTo(ThreadState.NOT_STARTED)
	}

	private fun stateOf(
		status: Int,
		suspended: Boolean,
	): ThreadState {
		val thread =
			JdiFake.of<ThreadReference> { name, _ ->
				when (name) {
					"status" -> status
					"isSuspended" -> suspended
					"name" -> "main"
					else -> null
				}
			}
		return runBlocking { ThreadInfo(thread.proxy, null).asLspModel().descriptor().state }
	}
}
