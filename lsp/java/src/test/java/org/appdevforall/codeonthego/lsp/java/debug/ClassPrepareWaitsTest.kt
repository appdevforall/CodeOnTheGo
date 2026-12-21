package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.InternalException
import com.sun.jdi.ReferenceType
import com.sun.jdi.VirtualMachine
import com.sun.jdi.event.ClassPrepareEvent
import com.sun.jdi.request.ClassPrepareRequest
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.EventRequestManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test

class ClassPrepareWaitsTest {
	private val activity = "com.example.MainActivity"

	private class Vm(
		prepared: Boolean,
	) {
		val suspendPolicy = mutableListOf<Int>()
		val request =
			JdiFake.of<ClassPrepareRequest> { name, args ->
				if (name == "setSuspendPolicy") suspendPolicy += args[0] as Int
				null
			}
		val requests =
			JdiFake.of<EventRequestManager> { name, _ ->
				if (name == "createClassPrepareRequest") request.proxy else null
			}
		val type = JdiFake.of<ReferenceType> { name, _ -> if (name == "isPrepared") prepared else null }
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				when (name) {
					"eventRequestManager" -> requests.proxy
					"classesByName" -> if (prepared) listOf(type.proxy) else emptyList<ReferenceType>()
					else -> null
				}
			}

		fun preparedEvent(request: EventRequest = this.request.proxy) =
			JdiFake.of<ClassPrepareEvent> { name, _ -> if (name == "request") request else null }.proxy
	}

	@Test
	fun `a class prepared before the wait ends it at once`() {
		val fake = Vm(prepared = true)

		val result = runBlocking { withTimeout(5_000) { ClassPrepareWaits(fake.vm.proxy).await(activity) } }

		assertThat(result).isTrue()
		assertThat(fake.requests.count("deleteEventRequest")).isEqualTo(1)
	}

	@Test
	fun `the prepare event of its request ends the wait without stopping the VM`() {
		val fake = Vm(prepared = false)
		val waits = ClassPrepareWaits(fake.vm.proxy)

		val result =
			runBlocking {
				val wait = async(start = CoroutineStart.UNDISPATCHED) { waits.await(activity) }
				yield()
				assertThat(waits.onPrepared(fake.preparedEvent())).isTrue()
				withTimeout(5_000) { wait.await() }
			}

		assertThat(result).isTrue()
		assertThat(fake.suspendPolicy).containsExactly(EventRequest.SUSPEND_NONE)
		assertThat(fake.request.count("addClassFilter")).isEqualTo(1)
		assertThat(fake.requests.count("deleteEventRequest")).isEqualTo(1)
	}

	@Test
	fun `a JDI failure that is not a disconnect ends the wait with false`() {
		val fake = Vm(prepared = false)
		val vm =
			JdiFake.of<VirtualMachine> { name, _ ->
				when (name) {
					"eventRequestManager" -> fake.requests.proxy
					"classesByName" -> throw InternalException("JDWP error", 502)
					else -> null
				}
			}

		val result = runBlocking { withTimeout(5_000) { ClassPrepareWaits(vm.proxy).await(activity) } }

		assertThat(result).isFalse()
		assertThat(fake.requests.count("deleteEventRequest")).isEqualTo(1)
	}

	@Test
	fun `a prepare event of another request is left to the breakpoint specs`() {
		val fake = Vm(prepared = false)
		val other = JdiFake.of<ClassPrepareRequest>().proxy

		assertThat(ClassPrepareWaits(fake.vm.proxy).onPrepared(fake.preparedEvent(other))).isFalse()
	}

	@Test
	fun `a VM that goes away ends the wait with false`() {
		val fake = Vm(prepared = false)
		val waits = ClassPrepareWaits(fake.vm.proxy)

		val result =
			runBlocking {
				val wait = async(start = CoroutineStart.UNDISPATCHED) { waits.await(activity) }
				waits.close()
				withTimeout(5_000) { wait.await() }
			}

		assertThat(result).isFalse()
		assertThat(fake.requests.count("deleteEventRequest")).isEqualTo(1)
	}

	@Test
	fun `a wait after the VM went away ends with false`() {
		val fake = Vm(prepared = false)
		val waits = ClassPrepareWaits(fake.vm.proxy)
		waits.close()

		assertThat(runBlocking { withTimeout(5_000) { waits.await(activity) } }).isFalse()
	}
}
