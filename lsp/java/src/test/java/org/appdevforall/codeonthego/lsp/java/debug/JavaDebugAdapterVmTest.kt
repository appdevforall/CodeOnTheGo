package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.ClassType
import com.sun.jdi.Field
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.LongValue
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.Connector
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.VMDisconnectEvent
import com.sun.jdi.request.BreakpointRequest
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.EventRequestManager
import com.sun.jdi.request.StepRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.model.Location
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.util.Collections
import com.sun.jdi.Location as JdiLocation

class JavaDebugAdapterVmTest {
	@Test
	fun `a VM that connects while another is attached is disposed`() {
		val adapter = JavaDebugAdapter()
		val first = JdiFake.of<VirtualMachine>()
		val attached = connection(adapter, first.proxy)
		adapter.vms += attached
		val gate = Gate()
		val second = gate.vm()

		adapter.onConnectedToVm(second.proxy)

		assertThat(gate.releases()).isEqualTo(1)
		assertThat(second.count("dispose")).isEqualTo(1)
		assertThat(first.count("dispose")).isEqualTo(0)
		assertThat(adapter.vms).containsExactly(attached)
	}

	@Test
	fun `a VM is unlisted before the client is told it disconnected`() {
		val client = clientOf()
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
		val client = clientOf()
		every { client.onAttach(any()) } throws IllegalStateException("attach failed") andThen Unit
		val adapter = adapterWith(client)
		val gate = Gate()
		val first = gate.vm(quiet)
		val second = quietVm()

		assertThrows(IllegalStateException::class.java) { adapter.onConnectedToVm(first.proxy) }

		assertThat(adapter.vms).isEmpty()
		assertThat(gate.releases()).isEqualTo(1)
		assertThat(first.count("dispose")).isEqualTo(1)

		adapter.onConnectedToVm(second.proxy)

		assertThat(second.count("dispose")).isEqualTo(0)
		assertThat(adapter.vms.map { it.vm }).containsExactly(second.proxy)
		verify(exactly = 2) { client.onAttach(any()) }
	}

	@Test
	fun `a new client takes over the attached VM, paused where it stopped`() {
		val old = mockk<IDebugClient>(relaxed = true)
		val new = mockk<IDebugClient>(relaxed = true)
		val adapter = adapterWith(old)
		val stop = DebugStop.At("7", Location(Source("Main.java", "/p/Main.java"), 3))
		val attached = connection(adapter, JdiFake.of<VirtualMachine>().proxy).also { it.stop = stop }
		adapter.vms += attached

		adapter.takeOver(adapter.listenerState, new)

		verify(exactly = 1) { new.onTakeOver(refEq(attached.client), stop) }
		assertThat(adapter.listenerState.client).isSameInstanceAs(new)
	}

	@Test
	fun `the same client connecting again does not take over its own VM`() {
		val client = mockk<IDebugClient>(relaxed = true)
		val adapter = adapterWith(client)
		adapter.vms += connection(adapter, JdiFake.of<VirtualMachine>().proxy)

		adapter.takeOver(adapter.listenerState, client)

		verify(exactly = 0) { client.onTakeOver(any(), any()) }
	}

	@Test
	fun `a VM that disconnects after a takeover tells the new client only`() {
		val old = mockk<IDebugClient>(relaxed = true)
		val new = mockk<IDebugClient>(relaxed = true)
		val adapter = adapterWith(old)
		val vm = JdiFake.of<VirtualMachine>()
		adapter.vms += connection(adapter, vm.proxy)

		adapter.takeOver(adapter.listenerState, new)
		adapter.vmDisconnectEvent(JdiFake.of<VMDisconnectEvent> { name, _ -> if (name == "virtualMachine") vm.proxy else null }.proxy)

		verify(exactly = 1) { new.onDisconnect(any()) }
		verify(exactly = 0) { old.onDisconnect(any()) }
	}

	@Test
	fun `a pause and a resume are remembered for the next client`() {
		val adapter = JavaDebugAdapter()
		val attached = connection(adapter, JdiFake.of<VirtualMachine>().proxy, mockk(relaxed = true))
		adapter.vms += attached

		runBlocking { adapter.suspendClient(attached.client) }
		assertThat(attached.stop).isEqualTo(DebugStop.ByUser)

		runBlocking { adapter.resumeClient(attached.client) }
		assertThat(attached.stop).isNull()
	}

	@Test
	fun `a pause is remembered before the VM suspends, and forgotten if that fails`() {
		val adapter = JavaDebugAdapter()
		lateinit var attached: VmConnection
		var stopDuringSuspend: DebugStop? = null
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				if (name == "suspend") {
					stopDuringSuspend = attached.stop
					throw IllegalStateException("suspend failed")
				}
				null
			}
		attached = connection(adapter, vm.proxy, mockk(relaxed = true))
		adapter.vms += attached

		runBlocking { adapter.suspendClient(attached.client) }

		assertThat(stopDuringSuspend).isEqualTo(DebugStop.ByUser)
		assertThat(attached.stop).isNull()
	}

	@Test
	fun `a resume that fails leaves the VM remembered as paused`() {
		val adapter = JavaDebugAdapter()
		val vm = JdiFake.of<VirtualMachine> { name, _ -> if (name == "resume") throw IllegalStateException("no") else null }
		val attached = connection(adapter, vm.proxy, mockk(relaxed = true)).also { it.stop = DebugStop.ByUser }
		adapter.vms += attached

		runBlocking { adapter.resumeClient(attached.client) }

		assertThat(attached.stop).isEqualTo(DebugStop.ByUser)
	}

	@Test
	fun `a breakpoint hit is remembered for the next client`() {
		val adapter = adapterWith(mockk(relaxed = true))
		val vm = JdiFake.of<VirtualMachine>()
		val attached = connection(adapter, vm.proxy)
		adapter.vms += attached
		val type = JdiFake.of<ClassType> { name, _ -> if (name == "availableStrata") emptyList<String>() else null }
		val location =
			JdiFake.of<JdiLocation> { name, _ ->
				when (name) {
					"lineNumber" -> 4
					"sourceName" -> "Main.java"
					"sourcePath" -> "p/Main.java"
					"declaringType" -> type.proxy
					else -> null
				}
			}
		val thread = JdiFake.of<ThreadReference> { name, _ -> if (name == "uniqueID") 7L else null }
		val event =
			JdiFake.of<BreakpointEvent> { name, _ ->
				when (name) {
					"virtualMachine" -> vm.proxy
					"location" -> location.proxy
					"thread" -> thread.proxy
					else -> null
				}
			}

		adapter.breakpointEvent(event.proxy)

		assertThat(attached.stop).isEqualTo(DebugStop.At("7", Location(Source("Main.java", "p/Main.java"), 3)))
	}

	@Test
	fun `a VM without the launch's code is let go, and the app's own VM after it is accepted`() {
		val client = clientOf(CODE)
		val adapter = adapterWith(client)
		val gate = Gate(code = CODE + 1)
		val stranger = gate.vm(quiet)
		val own = Gate(code = CODE).vm(quiet)

		adapter.onConnectedToVm(stranger.proxy)

		assertThat(adapter.vms).isEmpty()
		assertThat(gate.releases()).isEqualTo(1)
		assertThat(stranger.count("dispose")).isEqualTo(1)
		verify(exactly = 0) { client.onAttach(any()) }

		adapter.onConnectedToVm(own.proxy)

		assertThat(own.count("dispose")).isEqualTo(0)
		assertThat(adapter.vms.map { it.vm }).containsExactly(own.proxy)
		verify(exactly = 1) { client.onAttach(any()) }
	}

	/** A thread that was stopped [stops] times with [frames] Java frames on its stack. */
	private fun stoppedThread(
		name: String,
		stops: Int = 1,
		frames: Int = 0,
		onResume: () -> Unit = {},
	) = JdiFake.of<ThreadReference> { method, _ ->
		when (method) {
			"name" -> name
			"suspendCount" -> stops
			"frameCount" -> if (stops == 0) throw IncompatibleThreadStateException() else frames
			"resume" -> onResume()
			else -> null
		}
	}

	private fun wake(
		threads: List<JdiFake<ThreadReference>>,
		requests: JdiFake<EventRequestManager> = JdiFake.of(::noRequests),
	) {
		val adapter = JavaDebugAdapter()
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				when (name) {
					"allThreads" -> threads.map { it.proxy }
					"eventRequestManager" -> requests.proxy
					else -> null
				}
			}
		val attached = connection(adapter, vm.proxy)
		adapter.vms += attached
		adapter.wakeForMessages(attached.client)
	}

	private fun noRequests(
		name: String,
		args: Array<out Any?>,
	): Any? = if (name.endsWith("Requests")) emptyList<EventRequest>() else null

	@Test
	fun `only the threads that receive messages go on, however often the app was stopped`() {
		val runtime = stoppedThread("cotg-debug", stops = 2, frames = 5)
		// Android 9 to 13 name them with a capital B.
		val binders = listOf(stoppedThread("Binder:4711_1"), stoppedThread("binder:4711_2"), stoppedThread("binder:4711_3", stops = 0))
		val others = listOf(stoppedThread("main", stops = 2), stoppedThread("cotg-debug-keepalive"), stoppedThread("my binder: x"))

		wake(listOf(runtime) + binders + others)

		assertThat(runtime.count("resume")).isEqualTo(2)
		assertThat(binders.map { it.count("resume") }).containsExactly(1, 1, 0).inOrder()
		assertThat(others.map { it.count("resume") }).containsExactly(0, 0, 0)
	}

	@Test
	fun `a Binder thread that stopped in a call does not go on, as its code may be the user's`() {
		val inProvider = stoppedThread("binder:4711_1", frames = 12)
		val idle = stoppedThread("binder:4711_2")

		wake(listOf(inProvider, idle))

		assertThat(inProvider.count("resume")).isEqualTo(0)
		assertThat(idle.count("resume")).isEqualTo(1)
	}

	@Test
	fun `the breakpoints and steps are off before a thread goes on, or it would be stopped again`() {
		val order = Collections.synchronizedList(mutableListOf<String>())
		val breakpoint = JdiFake.of<BreakpointRequest> { name, _ -> if (name == "disable") order.add("breakpoint off") else null }
		val step = JdiFake.of<StepRequest> { name, _ -> if (name == "disable") order.add("step off") else null }
		val requests =
			JdiFake.of<EventRequestManager> { name, args ->
				when (name) {
					"breakpointRequests" -> listOf(breakpoint.proxy)
					"stepRequests" -> listOf(step.proxy)
					else -> noRequests(name, args)
				}
			}

		wake(listOf(stoppedThread("cotg-debug", onResume = { order.add("resume") })), requests)

		assertThat(order).containsExactly("breakpoint off", "step off", "resume").inOrder()
	}

	@Test
	fun `ending a paused app resumes nothing, and one that is gone is no error`() {
		val adapter = JavaDebugAdapter()
		val vm = JdiFake.of<VirtualMachine> { name, _ -> if (name == "exit") adapter.vms.clear() else null }
		val attached = connection(adapter, vm.proxy)
		adapter.vms += attached

		adapter.endClient(attached.client)

		assertThat(vm.count("exit")).isEqualTo(1)
		assertThat(vm.count("resume") + vm.count("dispose")).isEqualTo(0)

		val gone =
			JdiFake.of<VirtualMachine> { name, _ ->
				if (name == "exit") {
					adapter.vms.clear()
					throw VMDisconnectedException()
				}
				null
			}
		val last = connection(adapter, gone.proxy)
		adapter.vms += last
		adapter.endClient(last.client)
		assertThat(gone.count("exit")).isEqualTo(1)
	}

	@Test
	fun `ending an app waits until its VM is unlisted, or the next one is refused as a second`() {
		val client = clientOf()
		val adapter = adapterWith(client)
		lateinit var old: VmConnection
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				if (name == "exit") {
					// The disconnect event comes a little later, on the event thread.
					Thread {
						Thread.sleep(200)
						adapter.vms.remove(old)
					}.start()
				}
				null
			}
		old = connection(adapter, vm.proxy)
		adapter.vms += old

		adapter.endClient(old.client)
		val next = quietVm()
		adapter.onConnectedToVm(next.proxy)

		assertThat(adapter.vms.map { it.vm }).containsExactly(next.proxy)
	}

	@Test
	fun `ending an app unlists a VM that was gone before it was listed, or it blocks every later one`() {
		val client = clientOf()
		val adapter = adapterWith(client)
		// Its disconnect event came before the VM was listed, so no other follows.
		val gone = JdiFake.of<VirtualMachine> { name, _ -> if (name == "exit") throw VMDisconnectedException() else null }
		val dead = connection(adapter, gone.proxy)
		adapter.vms += dead

		adapter.endClient(dead.client)
		val next = quietVm()
		adapter.onConnectedToVm(next.proxy)

		assertThat(adapter.vms.map { it.vm }).containsExactly(next.proxy)
	}

	/** A client that expects only a VM that holds [code], or any VM without one. */
	private fun clientOf(code: Long? = null) =
		mockk<IDebugClient>(relaxed = true) {
			every { expectsVm(any()) } answers { code == null || code in firstArg<Set<Long>>() }
		}

	private val quiet: (String, Array<out Any?>) -> Any? = { name, _ ->
		when (name) {
			"name" -> "app"
			"version" -> "1"
			"allThreads" -> emptyList<ThreadReference>()
			else -> null
		}
	}

	/** A VM with no event handler and no threads, as far as the adapter reads one. */
	private fun quietVm() = JdiFake.of<VirtualMachine>(quiet)

	/** The target runtime's StartGate class, loaded in a VM. */
	private class Gate(
		code: Long = 0,
	) {
		private val field = JdiFake.of<Field>()
		private val value = JdiFake.of<LongValue> { name, _ -> if (name == "value") code else null }
		private val type =
			JdiFake.of<ClassType> { name, _ ->
				when (name) {
					"fieldByName" -> field.proxy
					"getValue" -> value.proxy
					else -> null
				}
			}

		fun vm(answer: (String, Array<out Any?>) -> Any? = { _, _ -> null }) =
			JdiFake.of<VirtualMachine> { name, args ->
				if (name == "classesByName" && args[0] == StartGateRelease.CLASS_NAME) listOf(type.proxy) else answer(name, args)
			}

		fun releases() = type.count("setValue")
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

	@Test
	fun `releaseStart releases the start gate of the client's VM`() {
		val adapter = JavaDebugAdapter()
		val gate = Gate()
		val attached = connection(adapter, gate.vm().proxy)
		adapter.vms += attached

		adapter.releaseStart(attached.client)

		assertThat(gate.releases()).isEqualTo(1)
	}

	@Test
	fun `releaseStart reaches the client's own VM when another session of the app is listed`() {
		val adapter = JavaDebugAdapter()
		val earlier = Gate()
		val later = Gate()
		val stale = connection(adapter, earlier.vm().proxy)
		val current = connection(adapter, later.vm().proxy)
		adapter.vms += stale
		adapter.vms += current
		// Equal values, but two clients: one session must not pass for the other.
		assertThat(current.client).isNotEqualTo(stale.client)

		adapter.releaseStart(current.client)

		assertThat(earlier.releases()).isEqualTo(0)
		assertThat(later.releases()).isEqualTo(1)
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
		attached.stop = DebugStop.ByUser

		val response = runBlocking { adapter.step(StepRequestParams(attached.client, StepType.Over)) }

		assertThat(response.result).isEqualTo(StepResult.Success)
		assertThat(stepRequest.count("enable")).isEqualTo(1)
		assertThat(vm.count("resume")).isEqualTo(1)
		assertThat(attached.stop).isNull()
		assertThat(thread.count("resume")).isEqualTo(0)
	}

	@Test
	fun `a step that fails to resume leaves the VM remembered as paused`() {
		val adapter = JavaDebugAdapter()
		val requests =
			JdiFake.of<EventRequestManager> { name, _ ->
				when (name) {
					"stepRequests" -> emptyList<StepRequest>()
					"createStepRequest" -> JdiFake.of<StepRequest>().proxy
					else -> null
				}
			}
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				when (name) {
					"eventRequestManager" -> requests.proxy
					"resume" -> throw IllegalStateException("no")
					else -> null
				}
			}
		val thread = JdiFake.of<ThreadReference> { name, _ -> if (name == "suspendCount") 1 else null }
		val threadState = mockk<ThreadState>(relaxed = true)
		every { threadState.current } returns ThreadInfo(thread.proxy, null)
		val attached = connection(adapter, vm.proxy, mockk(relaxed = true), threadState)
		adapter.vms += attached
		attached.stop = DebugStop.ByUser

		val result = runCatching { runBlocking { adapter.step(StepRequestParams(attached.client, StepType.Over)) } }

		assertThat(result.isFailure).isTrue()
		assertThat(vm.count("resume")).isEqualTo(1)
		assertThat(attached.stop).isEqualTo(DebugStop.ByUser)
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

	private companion object {
		const val CODE = 8_123_456_789_012_345
	}
}
