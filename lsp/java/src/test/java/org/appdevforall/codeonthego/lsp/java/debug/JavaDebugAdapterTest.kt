package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.InternalException
import com.sun.jdi.ThreadGroupReference
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import com.sun.jdi.request.EventRequestManager
import com.sun.jdi.request.StepRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.appdevforall.codeonthego.lsp.java.debug.utils.EvaluationContext
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** ADFA-7855, ADFA-7857: steps and Resume while the debugger may still read a variable of the stopped app. */
@RunWith(JUnit4::class)
class JavaDebugAdapterTest {
	private val log = CopyOnWriteArrayList<String>()

	@Volatile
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
	private val evaluations = EvaluationContext(maxWaitMs = 200)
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
		connections += VmConnection(client, vm, threadState, EventHandler(vm, threadState, false, adapter), evaluations)
	}

	private val methodRuns = CountDownLatch(1)
	private val methodCanEnd = CountDownLatch(1)

	@After
	fun tearDown() {
		methodCanEnd.countDown()
		evaluations.close()
	}

	@Test
	fun `a step waits for the method that reads a variable`() =
		runBlocking {
			val evaluation = async(Dispatchers.IO) { evaluations.evaluate(stopped) { readVariable() } }
			methodRuns.await()

			val step = async(Dispatchers.IO) { step() }
			delay(50)
			assertThat(log).isEmpty()
			methodCanEnd.countDown()

			assertThat(withTimeout(5_000) { step.await() }).isEqualTo(StepResult.Success)
			evaluation.await()
			assertThat(log).containsExactly("method ends", "step enabled", "step starts", "thread goes on").inOrder()
		}

	@Test
	fun `a step fails when a variable still takes too long, and the app stays stopped`() =
		runBlocking {
			val evaluation = async(Dispatchers.IO) { evaluations.evaluate(stopped) { readVariable() } }
			methodRuns.await()

			assertThat(step()).isInstanceOf(StepResult.Failure::class.java)

			methodCanEnd.countDown()
			evaluation.await()
			assertThat(log).containsExactly("method ends")
			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	@Test
	fun `a step does not start when another thread stopped during the wait`() =
		runBlocking {
			val evaluation = async(Dispatchers.IO) { evaluations.evaluate(stopped) { readVariable() } }
			methodRuns.await()
			val step = async(Dispatchers.IO) { step() }
			delay(50)

			threadState.setCurrentThread(other)
			methodCanEnd.countDown()

			assertThat(withTimeout(5_000) { step.await() }).isInstanceOf(StepResult.Failure::class.java)
			evaluation.await()
			assertThat(log).containsExactly("method ends")
			assertThat(threadState.current?.thread === other).isTrue()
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
	fun `a resume does not wait for a variable, and the thread goes on again after it`() =
		runBlocking {
			val evaluation = async(Dispatchers.IO) { evaluations.evaluate(stopped) { readVariable() } }
			methodRuns.await()

			assertThat(adapter.resumeClient(client)).isTrue()
			assertThat(log).containsExactly("app goes on")
			methodCanEnd.countDown()

			evaluation.await()
			assertThat(log).containsExactly("app goes on", "method ends", "thread goes on").inOrder()
			assertThat(step()).isInstanceOf(StepResult.Failure::class.java)
		}

	@Test
	fun `a resume that fails keeps the stopped thread`() =
		runBlocking {
			onVmResume = { throw InternalException() }

			assertThat(adapter.resumeClient(client)).isFalse()

			assertThat(threadState.current?.thread === stopped).isTrue()
		}

	@Test
	fun `a step does not start from a later stop of the same thread`() =
		runBlocking<Unit> {
			val evaluation = async(Dispatchers.IO) { evaluations.evaluate(stopped) { readVariable() } }
			methodRuns.await()
			val step = async(Dispatchers.IO) { step() }
			delay(50)

			// A breakpoint in the method that reads the variable.
			suspendCount = 1
			evaluations.onStop(stopped)

			assertThat(withTimeout(5_000) { step.await() }).isInstanceOf(StepResult.Failure::class.java)
			assertThat(log).isEmpty()
			methodCanEnd.countDown()
			evaluation.await()
		}

	private suspend fun step() = adapter.step(StepRequestParams(client, StepType.Over)) { log += "step starts" }.result

	/** Runs a method in the stopped thread, as toString() does. The VM counts the thread as running until it ends. */
	private fun readVariable(): String =
		evaluations.invoke(stopped) {
			suspendCount = 0
			methodRuns.countDown()
			methodCanEnd.await()
			suspendCount = 1
			log += "method ends"
			"value"
		}

	private fun thread(
		id: Long,
		vararg answers: Pair<String, () -> Any?>,
	) = fake<ThreadReference>("uniqueID" to { id }, "threadGroup" to { fake<ThreadGroupReference>() }, *answers)
}
