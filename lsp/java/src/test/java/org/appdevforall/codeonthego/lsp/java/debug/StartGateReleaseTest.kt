package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.ClassNotPreparedException
import com.sun.jdi.ClassType
import com.sun.jdi.Field
import com.sun.jdi.LongValue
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
	fun `the codes of every copy that can be read are found, and a VM with none or gone has none`() {
		fun gate(code: Long): ReferenceType {
			val field = JdiFake.of<Field>()
			val value = JdiFake.of<LongValue> { name, _ -> if (name == "value") code else null }
			return JdiFake
				.of<ClassType> { name, args ->
					when {
						name == "fieldByName" && args[0] == "code" -> field.proxy
						name == "getValue" && args[0] === field.proxy -> value.proxy
						else -> null
					}
				}.proxy
		}
		val gone = JdiFake.of<VirtualMachine> { _, _ -> throw VMDisconnectedException() }

		// Quick Build can load a copy that is not prepared yet.
		val failing = JdiFake.of<ClassType> { name, _ -> if (name == "fieldByName") throw ClassNotPreparedException() else null }.proxy

		assertThat(StartGateRelease.codes(vmWith(gate(0), gate(-42)).proxy)).containsExactly(0L, -42L)
		assertThat(StartGateRelease.codes(vmWith(failing, gate(-42)).proxy)).containsExactly(-42L)
		assertThat(StartGateRelease.codes(vmWith().proxy)).isEmpty()
		assertThat(StartGateRelease.codes(gone.proxy)).isEmpty()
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
