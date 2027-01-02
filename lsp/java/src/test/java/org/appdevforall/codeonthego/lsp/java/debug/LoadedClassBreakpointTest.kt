package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.AbsentInformationException
import com.sun.jdi.Location
import com.sun.jdi.Method
import com.sun.jdi.ReferenceType
import com.sun.jdi.VirtualMachine
import com.sun.jdi.request.BreakpointRequest
import com.sun.jdi.request.ClassPrepareRequest
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.EventRequestManager
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.java.debug.spec.BreakpointSpec
import org.appdevforall.codeonthego.lsp.java.debug.spec.SourceReferenceTypeSpec
import org.junit.Test

private const val CALLBACK_LINE = 20

/** Breakpoints in the classes that the app's Application loaded before the debugger attached (ADFA-7720). */
class LoadedClassBreakpointTest {
	private val breakpoint = JdiFake.of<BreakpointRequest>().proxy
	private val prepare = JdiFake.of<ClassPrepareRequest>().proxy
	private val requests =
		JdiFake.of<EventRequestManager> { name, _ ->
			when (name) {
				"createBreakpointRequest" -> breakpoint
				"createClassPrepareRequest" -> prepare
				else -> null
			}
		}
	private lateinit var application: ReferenceType
	private val vm: VirtualMachine =
		JdiFake
			.of<VirtualMachine> { name, args ->
				when (name) {
					"eventRequestManager" -> requests.proxy
					"classesByName" -> if (args[0] == "com.example.MyApp") listOf(application) else emptyList<ReferenceType>()
					else -> null
				}
			}.proxy

	@Test
	fun `a breakpoint in a callback that the Application made is set at once`() {
		application = loadedClass(nested = listOf(loadedClass(lines = { throw AbsentInformationException() }), loadedClass(CALLBACK_LINE)))
		val spec = spec()

		assertThat(spec.resolveEagerly(vm)).isSameInstanceAs(breakpoint)
		assertThat(spec.prepareRequest).isNull()
	}

	@Test
	fun `a breakpoint whose class is not loaded yet waits for it`() {
		application = loadedClass(nested = listOf(loadedClass(CALLBACK_LINE + 1)))
		val spec = spec()

		assertThat(spec.resolveEagerly(vm)).isNull()
		assertThat(spec.prepareRequest).isSameInstanceAs(prepare)
	}

	private fun spec() =
		BreakpointSpec(
			SourceReferenceTypeSpec(Source("MyApp.java", "/p/app/src/main/java/com/example/MyApp.java"), listOf("com.example.MyApp")),
			EventRequest.SUSPEND_ALL,
			CALLBACK_LINE,
			null,
		)

	private fun loadedClass(line: Int) =
		loadedClass(lines = {
			if (it ==
				line
			) {
				listOf(JdiFake.of<Location> { name, _ -> if (name == "method") JdiFake.of<Method>().proxy else null }.proxy)
			} else {
				emptyList()
			}
		})

	private fun loadedClass(
		nested: List<ReferenceType> = emptyList(),
		lines: (Any?) -> List<Location> = { emptyList() },
	): ReferenceType =
		JdiFake
			.of<ReferenceType> { name, args ->
				when (name) {
					"virtualMachine" -> vm
					"sourcePaths" -> listOf("com/example/MyApp.java")
					"locationsOfLine" -> lines(args.last())
					"nestedTypes" -> nested
					"isPrepared" -> true
					else -> null
				}
			}.proxy
}
