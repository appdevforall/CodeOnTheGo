package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.VirtualMachine
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.Event
import com.sun.jdi.event.EventIterator
import com.sun.jdi.event.EventQueue
import com.sun.jdi.event.EventSet
import com.sun.jdi.event.VMDisconnectEvent
import com.sun.jdi.event.VMStartEvent
import com.sun.jdi.request.EventRequest
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EventHandlerStartHoldTest {
	private val sets = LinkedBlockingQueue<EventSet>()
	private val removeCalls = Semaphore(0)
	private val interrupts = AtomicInteger()
	private val threadState = mockk<ThreadState>(relaxed = true)

	private val queue =
		JdiFake.of<EventQueue> { name, _ ->
			if (name == "remove") {
				removeCalls.release()
				sets.take()
			} else {
				null
			}
		}

	private val vm =
		JdiFake.of<VirtualMachine> { name, _ ->
			if (name == "eventQueue") queue.proxy else null
		}

	private val handler =
		EventHandler(
			vm = vm.proxy,
			threadState = threadState,
			stopOnVmStart = false,
			consumer =
				object : EventConsumer {
					override fun vmInterrupted() {
						interrupts.incrementAndGet()
					}
				},
		).also { it.startListening() }

	@After
	fun tearDown() {
		sets.put(eventSet(EventRequest.SUSPEND_NONE, JdiFake.of<VMDisconnectEvent>().proxy).proxy)
		handler.close()
	}

	@Test
	fun `a suspend-all start set is held until released, then resumed once`() {
		val start = eventSet(EventRequest.SUSPEND_ALL, JdiFake.of<VMStartEvent>().proxy)

		deliver(start)

		assertThat(start.count("resume")).isEqualTo(0)
		verify(exactly = 0) { threadState.setCurrentThread(any()) }
		assertThat(interrupts.get()).isEqualTo(0)

		handler.releaseStart()
		handler.releaseStart()

		assertThat(start.count("resume")).isEqualTo(1)
		assertThat(interrupts.get()).isEqualTo(0)
	}

	@Test
	fun `a release before the start set arrives resumes it on arrival`() {
		val start = eventSet(EventRequest.SUSPEND_ALL, JdiFake.of<VMStartEvent>().proxy)

		handler.releaseStart()
		deliver(start)

		assertThat(start.count("resume")).isEqualTo(1)
		assertThat(interrupts.get()).isEqualTo(0)
	}

	@Test
	fun `a suspend-none start set is resumed at once`() {
		val start = eventSet(EventRequest.SUSPEND_NONE, JdiFake.of<VMStartEvent>().proxy)

		deliver(start)

		assertThat(start.count("resume")).isEqualTo(1)
		assertThat(interrupts.get()).isEqualTo(0)
	}

	@Test
	fun `a suspend-all breakpoint set still stops the VM`() {
		val hit = eventSet(EventRequest.SUSPEND_ALL, JdiFake.of<BreakpointEvent>().proxy)

		deliver(hit)

		assertThat(hit.count("resume")).isEqualTo(0)
		assertThat(interrupts.get()).isEqualTo(1)
	}

	/** Hands [set] to the handler and waits until it has handled it and asks for the next. */
	private fun deliver(set: JdiFake<EventSet>) {
		assertThat(removeCalls.tryAcquire(1, 5, TimeUnit.SECONDS)).isTrue()
		sets.put(set.proxy)
		assertThat(removeCalls.tryAcquire(1, 5, TimeUnit.SECONDS)).isTrue()
		removeCalls.release()
	}

	private fun eventSet(
		policy: Int,
		vararg events: Event,
	) = JdiFake.of<EventSet> { name, _ ->
		when (name) {
			"suspendPolicy" -> policy
			"eventIterator" -> ListEventIterator(events.toList())
			"size" -> events.size
			"iterator" -> events.toMutableList().iterator()
			else -> null
		}
	}

	internal class ListEventIterator(
		events: List<Event>,
	) : EventIterator {
		private val delegate = events.iterator()

		override fun hasNext() = delegate.hasNext()

		override fun next(): Event = delegate.next()

		override fun nextEvent(): Event = delegate.next()

		override fun remove() = throw UnsupportedOperationException()
	}
}
