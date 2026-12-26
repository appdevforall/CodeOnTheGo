package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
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
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADFA-7849: the client may ask for a step as soon as it hears of a stop. */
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
	fun `a step that ends at once keeps the thread that it stopped`() {
		// The step's event comes before the call that resumes the thread is over.
		val stepped =
			fake<ThreadReference>(
				"uniqueID" to { 2L },
				"threadGroup" to { fake<ThreadGroupReference>() },
				"name" to { "main" },
				"suspendCount" to { 1 },
				"resume" to { threadState.setCurrentThread(main) },
			)
		threadState.addThread(stepped)
		threadState.setCurrentThread(stepped)
		val adapter = JavaDebugAdapter()
		val capabilities = RemoteClientCapabilities(true, true, true, true, true, true)
		val client = RemoteClient("app", "1", capabilities, adapter)
		val connection = VmConnection(client, vm, threadState, EventHandler(vm, threadState, false, adapter))

		@Suppress("UNCHECKED_CAST")
		val connections =
			JavaDebugAdapter::class.java
				.getDeclaredField("vms")
				.apply { isAccessible = true }
				.get(adapter) as MutableCollection<VmConnection>
		connections += connection

		val response = runBlocking { adapter.step(StepRequestParams(client, StepType.Over)) }

		assertThat(response.result).isEqualTo(StepResult.Success)
		assertThat(threadState.current?.thread === main).isTrue()
	}

	/** Runs the handler until it has dealt with [event] and asks for the next one. */
	private fun handle(
		event: Event,
		stopAtStep: Boolean = true,
	) {
		events +=
			fake<EventSet>(
				"suspendPolicy" to { EventRequest.SUSPEND_ALL },
				"size" to { 1 },
				"iterator" to { mutableListOf(event).iterator() },
				"eventIterator" to { SingleEvent(event) },
			)
		val client =
			object : EventConsumer {
				override fun breakpointEvent(e: BreakpointEvent) {
					threadAtReport = threadState.current?.thread
				}

				override fun stepEvent(e: StepEvent): Boolean {
					threadAtReport = threadState.current?.thread
					return stopAtStep
				}
			}
		EventHandler(vm, threadState, stopOnVmStart = false, client).use {
			it.startListening()
			assertThat(allHandled.await(10, TimeUnit.SECONDS)).isTrue()
		}
	}

	private fun nextEvents(): EventSet =
		events.removeFirstOrNull() ?: run {
			allHandled.countDown()
			Thread.sleep(Long.MAX_VALUE)
			error("unreachable")
		}

	private class SingleEvent(
		event: Event,
	) : EventIterator,
		MutableIterator<Event> by mutableListOf(event).iterator() {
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
