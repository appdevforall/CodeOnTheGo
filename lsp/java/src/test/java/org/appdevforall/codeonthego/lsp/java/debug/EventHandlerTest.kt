package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.InternalException
import com.sun.jdi.ThreadGroupReference
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.Event
import com.sun.jdi.event.EventIterator
import com.sun.jdi.event.EventQueue
import com.sun.jdi.event.EventSet
import com.sun.jdi.event.StepEvent
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.EventRequestManager
import com.sun.jdi.request.StepRequest
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResponse
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADFA-7855: the client may ask for a step as soon as it hears of a stop, and a step can end at once. */
@RunWith(JUnit4::class)
class EventHandlerTest {
	private val events = ArrayDeque<EventSet>()
	private val allHandled = CountDownLatch(1)

	private val main = fake<ThreadReference>("uniqueID" to { 1L }, "threadGroup" to { fake<ThreadGroupReference>() })
	private val queue = fake<EventQueue>("remove" to { nextEvents() })
	private val requests =
		fake<EventRequestManager>("stepRequests" to { emptyList<StepRequest>() }, "createStepRequest" to { fake<StepRequest>() })
	private val vm =
		fake<VirtualMachine>(
			"allThreads" to { listOf(main) },
			"eventQueue" to { queue },
			"eventRequestManager" to { requests },
		)
	private val threadState = ThreadState(vm).apply { initThreads() }

	private var threadAtReport: ThreadReference? = null
	private var reports = 0

	@Test
	fun `the stopped thread is known when the client hears of a breakpoint`() {
		handle(fake<BreakpointEvent>("thread" to { main }))

		assertThat(threadAtReport === main).isTrue()
	}

	@Test
	fun `the stopped thread is known when the client hears of a step`() {
		handle(fake<StepEvent>("thread" to { main }))

		assertThat(threadAtReport === main).isTrue()
		assertThat(threadState.current?.thread === main).isTrue()
	}

	@Test
	fun `a step that goes on by itself leaves no current thread`() {
		handle(fake<StepEvent>("thread" to { main }), stopAtStep = false)

		assertThat(threadState.current).isNull()
	}

	@Test
	fun `a step that goes on by itself keeps the stop of another thread`() {
		val other = fake<ThreadReference>("uniqueID" to { 3L }, "threadGroup" to { fake<ThreadGroupReference>() })
		threadState.addThread(other)
		threadState.setCurrentThread(other)

		handle(fake<StepEvent>("thread" to { main }), stopAtStep = false)

		assertThat(threadState.current?.thread === other).isTrue()
	}

	@Test
	fun `a step that ends on a breakpoint is reported once`() {
		handle(fake<StepEvent>("thread" to { main }), fake<BreakpointEvent>("thread" to { main }))

		assertThat(reports).isEqualTo(1)
	}

	@Test
	fun `a breakpoint is reported when the step to it goes on by itself`() {
		handle(fake<StepEvent>("thread" to { main }), fake<BreakpointEvent>("thread" to { main }), stopAtStep = false)

		assertThat(reports).isEqualTo(1)
		assertThat(threadState.current?.thread === main).isTrue()
	}

	@Test
	fun `a step that ends at once keeps the thread that it stopped`() {
		// The step's event comes before the call that resumes the thread is over.
		val result = runCatching { step { threadState.setCurrentThread(main) } }

		assertThat(result.getOrThrow().result).isEqualTo(StepResult.Success)
		assertThat(threadState.current?.thread === main).isTrue()
	}

	@Test
	fun `a step that cannot resume the app keeps the stopped thread`() {
		val result = runCatching { step { throw InternalException() } }

		assertThat(result.exceptionOrNull()).isInstanceOf(InternalException::class.java)
		assertThat(threadState.current?.thread?.name()).isEqualTo("stepped")
	}

	/** Asks for a step in a thread that is stopped, and runs [resume] when the thread is to go on. */
	private fun step(resume: () -> Unit): StepResponse {
		val stepped =
			fake<ThreadReference>(
				"uniqueID" to { 2L },
				"threadGroup" to { fake<ThreadGroupReference>() },
				"name" to { "stepped" },
				"suspendCount" to { 1 },
				"resume" to resume,
			)
		threadState.addThread(stepped)
		threadState.setCurrentThread(stepped)
		val adapter = JavaDebugAdapter()
		val capabilities = RemoteClientCapabilities(true, true, true, true, true, true)
		val client = RemoteClient("app", "1", capabilities, adapter)

		@Suppress("UNCHECKED_CAST")
		val connections =
			JavaDebugAdapter::class.java
				.getDeclaredField("vms")
				.apply { isAccessible = true }
				.get(adapter) as MutableCollection<VmConnection>
		return VmConnection(client, vm, threadState, EventHandler(vm, threadState, false, adapter)).use {
			connections += it
			runBlocking { adapter.step(StepRequestParams(client, StepType.Over)) }
		}
	}

	/** Runs the handler until it has dealt with [set] and asks for the next one. */
	private fun handle(
		vararg set: Event,
		stopAtStep: Boolean = true,
	) {
		events +=
			fake<EventSet>(
				"suspendPolicy" to { EventRequest.SUSPEND_ALL },
				"size" to { set.size },
				"iterator" to { set.toMutableList().iterator() },
				"eventIterator" to { Events(set.toMutableList()) },
			)
		val client =
			object : EventConsumer {
				override fun breakpointEvent(e: BreakpointEvent) {
					report()
				}

				override fun stepEvent(e: StepEvent): Boolean {
					if (stopAtStep) report()
					return stopAtStep
				}
			}
		EventHandler(vm, threadState, stopOnVmStart = false, client).use {
			it.startListening()
			assertThat(allHandled.await(10, TimeUnit.SECONDS)).isTrue()
		}
	}

	private fun report() {
		reports++
		threadAtReport = threadState.current?.thread
	}

	private fun nextEvents(): EventSet =
		events.removeFirstOrNull() ?: run {
			allHandled.countDown()
			Thread.sleep(Long.MAX_VALUE)
			error("unreachable")
		}

	private class Events(
		set: MutableList<Event>,
	) : EventIterator,
		MutableIterator<Event> by set.iterator() {
		override fun nextEvent(): Event = next()
	}

	/** A JDI object that has only [answers]. MockK cannot make one: the JDK does not open that package. */
	private inline fun <reified T : Any> fake(vararg answers: Pair<String, () -> Any?>): T {
		val byName = answers.toMap()
		return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, args ->
			when {
				method.name in byName -> byName.getValue(method.name)()
				method.name == "equals" -> self === args[0]
				method.name == "hashCode" -> System.identityHashCode(self)
				method.name == "toString" -> "fake ${T::class.java.simpleName}"
				method.returnType == Boolean::class.javaPrimitiveType -> false
				else -> null
			}
		} as T
	}
}
