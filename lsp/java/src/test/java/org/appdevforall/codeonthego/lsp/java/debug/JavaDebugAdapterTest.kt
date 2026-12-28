package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.InternalException
import com.sun.jdi.Location
import com.sun.jdi.ReferenceType
import com.sun.jdi.ThreadGroupReference
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import com.sun.jdi.request.EventRequestManager
import com.sun.jdi.request.StepRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CopyOnWriteArrayList

/** ADFA-7855, ADFA-7857: what a step and a resume tell the VM and the client. */
@RunWith(JUnit4::class)
class JavaDebugAdapterTest {
	private val log = CopyOnWriteArrayList<String>()

	private var suspendCount = 1
	private var onThreadResume: () -> Unit = {}
	private var onVmResume: () -> Unit = {}

	private val stopped =
		thread(
			1,
			"name" to { "stopped" },
			"suspendCount" to { suspendCount },
			"isSuspended" to { suspendCount > 0 },
			"resume" to {
				log += "thread goes on"
				onThreadResume()
			},
		)
	private val other = thread(2)
	private val request = fake<StepRequest>("enable" to { log += "step enabled" })
	private val requests =
		fake<EventRequestManager>(
			"stepRequests" to { emptyList<StepRequest>() },
			"createStepRequest" to { request },
			"deleteEventRequest" to { log += "step deleted" },
		)
	private val vm =
		fake<VirtualMachine>(
			"allThreads" to { listOf(stopped, other) },
			"eventRequestManager" to { requests },
			"resume" to {
				log += "app goes on"
				onVmResume()
			},
		)
	private val threadState = ThreadState(vm).apply { initThreads() }
	private val adapter = JavaDebugAdapter()
	private val client = RemoteClient("app", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)

	init {
		threadState.setCurrentThread(stopped)
		@Suppress("UNCHECKED_CAST")
		val connections =
			JavaDebugAdapter::class.java
				.getDeclaredField("vms")
				.apply { isAccessible = true }
				.get(adapter) as MutableCollection<VmConnection>
		connections += VmConnection(client, vm, threadState, EventHandler(vm, threadState, false, adapter))
	}

	@Test
	fun `the client hears of a breakpoint when its thread is known`() {
		threadState.setCurrentThread(null)
		var known: ThreadReference? = null
		listen(fake("onBreakpointHit" to { known = threadState.current?.thread }))

		adapter.breakpointEvent(fake("virtualMachine" to { vm }, "thread" to { stopped }, "location" to { line3 }))

		assertThat(known === stopped).isTrue()
	}

	@Test
	fun `the client hears of the end of a step when its thread is known`() {
		threadState.setCurrentThread(null)
		var known: ThreadReference? = null
		listen(fake("onStep" to { known = threadState.current?.thread }))

		adapter.stepEvent(fake("virtualMachine" to { vm }, "thread" to { stopped }, "location" to { line3 }))

		assertThat(known === stopped).isTrue()
	}

	@Test
	fun `a step tells the client that it starts right before the thread goes on`() =
		runBlocking {
			assertThat(step()).isEqualTo(StepResult.Success)

			assertThat(log).containsExactly("step enabled", "step starts", "thread goes on").inOrder()
			assertThat(threadState.current).isNull()
		}

	@Test
	fun `a step does not start in a thread that is not suspended`() =
		runBlocking {
			suspendCount = 0

			assertThat(step()).isInstanceOf(StepResult.Failure::class.java)

			assertThat(log).isEmpty()
			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	@Test
	fun `a step that ends at once keeps the thread that it stopped`() =
		runBlocking {
			// The step's event comes before the call that resumes the thread is over.
			onThreadResume = { threadState.setCurrentThread(stopped) }

			assertThat(step()).isEqualTo(StepResult.Success)

			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	@Test
	fun `a step that cannot resume the app leaves no request behind and keeps the stopped thread`() =
		runBlocking {
			onThreadResume = { throw InternalException() }

			val result = runCatching { step() }

			assertThat(result.exceptionOrNull()).isInstanceOf(InternalException::class.java)
			assertThat(log).containsExactly("step enabled", "step starts", "thread goes on", "step deleted").inOrder()
			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	@Test
	fun `a resume that fails keeps the stopped thread`() =
		runBlocking {
			onVmResume = { throw InternalException() }

			assertThat(adapter.resumeClient(client)).isFalse()

			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	private val line3 =
		fake<Location>(
			"declaringType" to { fake<ReferenceType>("availableStrata" to { emptyList<String>() }, "name" to { "Main" }) },
			"sourceName" to { "Main.java" },
			"sourcePath" to { "Main.java" },
			"lineNumber" to { 3 },
		)

	private fun listen(debugClient: IDebugClient) {
		// Mocked: its connector is a class that the JDK does not export.
		val listener = mockk<ListenerState> { every { client } returns debugClient }
		JavaDebugAdapter::class.java
			.getDeclaredField("_listenerState")
			.apply { isAccessible = true }
			.set(adapter, listener)
	}

	private suspend fun step() = adapter.step(StepRequestParams(client, StepType.Over)) { log += "step starts" }.result

	private fun thread(
		id: Long,
		vararg answers: Pair<String, () -> Any?>,
	) = fake<ThreadReference>("uniqueID" to { id }, "threadGroup" to { fake<ThreadGroupReference>() }, *answers)
}
