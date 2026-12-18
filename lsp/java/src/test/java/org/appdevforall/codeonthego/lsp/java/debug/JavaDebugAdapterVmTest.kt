package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.Connector
import io.mockk.mockk
import io.mockk.verify
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress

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
	fun `releaseStart releases the start hold of the client's VM`() {
		val adapter = JavaDebugAdapter()
		val handler = mockk<EventHandler>(relaxed = true)
		val attached = connection(adapter, JdiFake.of<VirtualMachine>().proxy, handler)
		adapter.vms += attached

		adapter.releaseStart(attached.client)

		verify(exactly = 1) { handler.releaseStart() }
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
	) = VmConnection(
		client =
			RemoteClient(
				name = "app",
				version = "1",
				capabilities = RemoteClientCapabilities(true, true, true, true, true, true),
				adapter = adapter,
			),
		vm = vm,
		threadState = mockk(relaxed = true),
		eventHandler = eventHandler,
		evalContext = mockk(relaxed = true),
	)
}
