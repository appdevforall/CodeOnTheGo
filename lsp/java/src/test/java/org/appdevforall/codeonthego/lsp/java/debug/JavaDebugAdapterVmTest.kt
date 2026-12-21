package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.Connector
import com.sun.jdi.event.Event
import com.sun.jdi.event.EventQueue
import com.sun.jdi.event.EventSet
import com.sun.jdi.event.VMDisconnectEvent
import com.sun.jdi.event.VMStartEvent
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.EventRequestManager
import com.sun.jdi.request.StepRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class JavaDebugAdapterVmTest {
	@Test
	fun `a VM that connects while another is attached is disposed`() {
		val adapter = JavaDebugAdapter()
		val first = JdiFake.of<VirtualMachine>()
		val attached = connection(adapter, first.proxy)
		adapter.vms += attached
		val second = JdiFake.of<VirtualMachine>()

		adapter.onConnectedToVm(second.proxy)

		assertThat(second.count("dispose")).isEqualTo(1)
		assertThat(first.count("dispose")).isEqualTo(0)
		assertThat(adapter.vms).containsExactly(attached)
	}

	@Test
	fun `a VM whose attach fails is released from its start`() {
		val start = startSet(EventRequest.SUSPEND_ALL, JdiFake.of<VMStartEvent>().proxy)
		val sets = LinkedBlockingQueue<EventSet>(listOf(start.proxy))
		val queue = JdiFake.of<EventQueue> { name, _ -> if (name == "remove") sets.take() else null }
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				when (name) {
					"name" -> "app"
					"version" -> "1"
					"canBeModified" -> true
					"eventQueue" -> queue.proxy
					"allThreads" -> emptyList<ThreadReference>()
					else -> null
				}
			}
		// Not listening, so the client's onAttach cannot be reached: the attach fails.
		val adapter = JavaDebugAdapter()

		try {
			assertThrows(NullPointerException::class.java) { adapter.onConnectedToVm(vm.proxy) }

			// Released by the hold, or by the dispose that follows it and resumes the VM whatever
			// the event thread got to: both end the wait, whichever wins the race.
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (start.count("resume") + vm.count("dispose") == 0 && System.nanoTime() < deadline) Thread.sleep(10)
			assertThat(start.count("resume")).isAtMost(1)
			assertThat(start.count("resume") + vm.count("dispose")).isAtLeast(1)
		} finally {
			sets.put(startSet(EventRequest.SUSPEND_NONE, JdiFake.of<VMDisconnectEvent>().proxy).proxy)
			adapter.vms.forEach { it.eventHandler?.close() }
		}
	}

	@Test
	fun `a VM is unlisted before the client is told it disconnected`() {
		val client = mockk<IDebugClient>(relaxed = true)
		val adapter = adapterWith(client)
		val first = JdiFake.of<VirtualMachine>()
		adapter.vms += connection(adapter, first.proxy)
		val second = quietVm()
		var listedAtNotice: List<VmConnection>? = null
		every { client.onDisconnect(any()) } answers {
			listedAtNotice = adapter.vms.toList()
			// A Restart starts the next VM as soon as the client reports detached.
			Thread { adapter.onConnectedToVm(second.proxy) }.apply { start() }.join()
		}

		adapter.vmDisconnectEvent(JdiFake.of<VMDisconnectEvent> { name, _ -> if (name == "virtualMachine") first.proxy else null }.proxy)

		assertThat(listedAtNotice).isEmpty()
		assertThat(second.count("dispose")).isEqualTo(0)
		verify(exactly = 1) { client.onAttach(any()) }
		assertThat(first.count("dispose")).isEqualTo(1)
		assertThat(adapter.vms.map { it.vm }).containsExactly(second.proxy)
	}

	@Test
	fun `a VM whose attach fails is unlisted and disposed, and the next VM is accepted`() {
		val client = mockk<IDebugClient>(relaxed = true)
		every { client.onAttach(any()) } throws IllegalStateException("attach failed") andThen Unit
		val adapter = adapterWith(client)
		val first = quietVm()
		val second = quietVm()

		assertThrows(IllegalStateException::class.java) { adapter.onConnectedToVm(first.proxy) }

		assertThat(adapter.vms).isEmpty()
		assertThat(first.count("dispose")).isEqualTo(1)

		adapter.onConnectedToVm(second.proxy)

		assertThat(second.count("dispose")).isEqualTo(0)
		assertThat(adapter.vms.map { it.vm }).containsExactly(second.proxy)
		verify(exactly = 2) { client.onAttach(any()) }
	}

	/** A VM with no event handler and no threads, as far as the adapter reads one. */
	private fun quietVm() =
		JdiFake.of<VirtualMachine> { name, _ ->
			when (name) {
				"name" -> "app"
				"version" -> "1"
				"allThreads" -> emptyList<ThreadReference>()
				else -> null
			}
		}

	/**
	 * An adapter whose listener belongs to [client]. The state is allocated without its
	 * constructor: the connector it holds is a class of the JDK's non-exported jdi package here.
	 */
	private fun adapterWith(client: IDebugClient): JavaDebugAdapter {
		val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
		val unsafe = unsafeField.get(null)
		val state =
			unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, ListenerState::class.java)
		ListenerState::class.java
			.getDeclaredField("client")
			.apply { isAccessible = true }
			.set(state, client)
		val adapter = JavaDebugAdapter()
		JavaDebugAdapter::class.java
			.getDeclaredField("_listenerState")
			.apply { isAccessible = true }
			.set(adapter, state)
		return adapter
	}

	private fun startSet(
		policy: Int,
		vararg events: Event,
	) = JdiFake.of<EventSet> { name, _ ->
		when (name) {
			"suspendPolicy" -> policy
			"eventIterator" -> EventHandlerStartHoldTest.ListEventIterator(events.toList())
			"size" -> events.size
			"iterator" -> events.toMutableList().iterator()
			else -> null
		}
	}

	@Test
	fun `releaseStart releases the start hold of the client's VM`() {
		val adapter = JavaDebugAdapter()
		val handler = mockk<EventHandler>(relaxed = true)
		val attached = connection(adapter, JdiFake.of<VirtualMachine>().proxy, handler)
		adapter.vms += attached

		adapter.releaseStart(attached.client)

		verify(exactly = 1) { handler.releaseStart() }
	}

	@Test
	fun `releaseStart reaches the client's own VM when another session's client is equal`() {
		val adapter = JavaDebugAdapter()
		val earlier = mockk<EventHandler>(relaxed = true)
		val later = mockk<EventHandler>(relaxed = true)
		val stale = connection(adapter, JdiFake.of<VirtualMachine>().proxy, earlier)
		val current = connection(adapter, JdiFake.of<VirtualMachine>().proxy, later)
		adapter.vms += stale
		adapter.vms += current
		assertThat(current.client).isEqualTo(stale.client)

		adapter.releaseStart(current.client)

		verify(exactly = 0) { earlier.releaseStart() }
		verify(exactly = 1) { later.releaseStart() }
	}

	@Test
	fun `a step resumes every thread a SUSPEND_ALL stop suspended`() {
		val adapter = JavaDebugAdapter()
		val stepRequest = JdiFake.of<StepRequest>()
		val requests =
			JdiFake.of<EventRequestManager> { name, _ ->
				when (name) {
					"stepRequests" -> emptyList<StepRequest>()
					"createStepRequest" -> stepRequest.proxy
					else -> null
				}
			}
		val vm = JdiFake.of<VirtualMachine> { name, _ -> if (name == "eventRequestManager") requests.proxy else null }
		val thread = JdiFake.of<ThreadReference> { name, _ -> if (name == "suspendCount") 1 else null }
		val threadState = mockk<ThreadState>(relaxed = true)
		every { threadState.current } returns ThreadInfo(thread.proxy, null)
		val attached = connection(adapter, vm.proxy, mockk(relaxed = true), threadState)
		adapter.vms += attached

		val response = runBlocking { adapter.step(StepRequestParams(attached.client, StepType.Over)) }

		assertThat(response.result).isEqualTo(StepResult.Success)
		assertThat(stepRequest.count("enable")).isEqualTo(1)
		assertThat(vm.count("resume")).isEqualTo(1)
		assertThat(thread.count("resume")).isEqualTo(0)
	}

	@Test
	fun `the listener binds loopback`() {
		// The arguments of the bundled jdi-support SocketListeningConnector. It cannot be built
		// here: on a host JVM the JDK's own copy of the class shadows it.
		val args =
			mapOf<String, Connector.Argument>(
				"port" to StoredArgument(),
				"localAddress" to StoredArgument(),
			)

		JdwpOptions.listenOnLoopback(args)

		val localAddress = args.getValue(JdwpOptions.CONNECTOR_LOCAL_ADDRESS).value()
		assertThat(localAddress).isEqualTo("127.0.0.1")
		assertThat(InetAddress.getByName(localAddress).isLoopbackAddress).isTrue()
	}

	@Test
	fun `a connector that cannot bind an address is refused`() {
		val args = mapOf<String, Connector.Argument>("port" to StoredArgument())

		assertThrows(IllegalStateException::class.java) { JdwpOptions.listenOnLoopback(args) }
	}

	@Test
	fun `a connector that ignores the address is refused`() {
		val ignoring = JdiFake.of<Connector.Argument> { name, _ -> if (name == "value") "" else null }
		val args = mapOf(JdwpOptions.CONNECTOR_LOCAL_ADDRESS to ignoring.proxy)

		assertThrows(IllegalStateException::class.java) { JdwpOptions.listenOnLoopback(args) }
	}

	private class StoredArgument : Connector.Argument {
		private var value = ""

		override fun name() = "arg"

		override fun label() = "arg"

		override fun description() = "arg"

		override fun value() = value

		override fun setValue(value: String) {
			this.value = value
		}

		override fun isValid(value: String) = true

		override fun mustSpecify() = false
	}

	private fun connection(
		adapter: JavaDebugAdapter,
		vm: VirtualMachine,
		eventHandler: EventHandler? = null,
		threadState: ThreadState = mockk(relaxed = true),
	) = VmConnection(
		client =
			RemoteClient(
				name = "app",
				version = "1",
				capabilities = RemoteClientCapabilities(true, true, true, true, true, true),
				adapter = adapter,
			),
		vm = vm,
		threadState = threadState,
		eventHandler = eventHandler,
		evalContext = mockk(relaxed = true),
	)
}
