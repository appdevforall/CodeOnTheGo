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
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADFA-7855: the client may ask for a step as soon as it hears of a stop, and a step can end at once. */
@RunWith(JUnit4::class)
class EventHandlerTest {
	private val events = ArrayDeque<EventSet>()
	private val allHandled = CountDownLatch(1)

	private val main = fake<ThreadReference>("uniqueID" to { 1L }, "threadGroup" to { fake<ThreadGroupReference>() })
	private val queue = fake<EventQueue>("remove" to { nextEvents() })
	private val vm =
		fake<VirtualMachine>(
			"allThreads" to { listOf(main) },
			"eventQueue" to { queue },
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
}
