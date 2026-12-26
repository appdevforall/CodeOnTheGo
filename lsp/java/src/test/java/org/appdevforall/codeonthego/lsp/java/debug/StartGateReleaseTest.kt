package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.ClassType
import com.sun.jdi.Field
import com.sun.jdi.ReferenceType
import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.VirtualMachine
import org.junit.Test

class StartGateReleaseTest {
	private fun gateType(failing: Boolean = false): JdiFake<ClassType> {
		val field = JdiFake.of<Field>()
		return JdiFake.of { name, _ ->
			when (name) {
				"fieldByName" -> field.proxy
				"setValue" -> if (failing) throw VMDisconnectedException() else null
				else -> null
			}
		}
	}

	private fun vmWith(vararg types: ReferenceType) =
		JdiFake.of<VirtualMachine> { name, args ->
			if (name == "classesByName" && args[0] == StartGateRelease.CLASS_NAME) types.toList() else null
		}

	@Test
	fun `every loaded copy of the gate is released, as Quick Build loads it twice`() {
		val first = gateType()
		val second = gateType()

		val released = StartGateRelease.release(vmWith(first.proxy, second.proxy).proxy)

		assertThat(released).isEqualTo(2)
		assertThat(first.count("setValue")).isEqualTo(1)
		assertThat(second.count("setValue")).isEqualTo(1)
	}

	@Test
	fun `a copy that fails does not stop the others`() {
		val failing = gateType(failing = true)
		val good = gateType()

		val released = StartGateRelease.release(vmWith(failing.proxy, good.proxy).proxy)

		assertThat(released).isEqualTo(1)
		assertThat(good.count("setValue")).isEqualTo(1)
	}

	@Test
	fun `a VM with no gate releases nothing and does not throw`() {
		assertThat(StartGateRelease.release(vmWith().proxy)).isEqualTo(0)
	}

	@Test
	fun `a VM that is gone releases nothing and does not throw`() {
		val gone = JdiFake.of<VirtualMachine> { _, _ -> throw VMDisconnectedException() }

		assertThat(StartGateRelease.release(gone.proxy)).isEqualTo(0)
	}
}
