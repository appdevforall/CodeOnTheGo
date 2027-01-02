package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.InternalException
import com.sun.jdi.ReferenceType
import com.sun.jdi.VirtualMachine
import com.sun.jdi.request.BreakpointRequest
import com.sun.jdi.request.ClassPrepareRequest
import com.sun.jdi.request.EventRequestManager
import org.appdevforall.codeonthego.lsp.debug.model.PositionalBreakpoint
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.java.debug.spec.BreakpointSpec
import org.appdevforall.codeonthego.lsp.java.debug.spec.EventRequestSpecList
import org.junit.Test
import java.lang.reflect.Proxy

/** ADFA-7973: a change in one file must not take away the breakpoints that are set in the others. */
class RetainBreakpointsTest {
	private val deleted = mutableListOf<Any?>()
	private val prepareRequest = fake<ClassPrepareRequest>()
	private val requestManager =
		fake<EventRequestManager> { name, args ->
			if (name == "deleteEventRequest") deleted += args.single()
			if (name == "createClassPrepareRequest") prepareRequest else null
		}
	private var loadedClasses: () -> List<ReferenceType> = { emptyList() }
	private val specs =
		EventRequestSpecList(
			fake<VirtualMachine> { name, _ -> if (name == "classesByName") loadedClasses() else requestManager },
		)

	@Test
	fun `a breakpoint that is set and still wanted keeps its request`() {
		val spec = setBreakpoint(FIRST, line = 3)

		val kept = specs.retainBreakpoints(listOf(definition(FIRST, line = 3), definition(SECOND, line = 7)))

		assertThat(kept).containsExactly(definition(FIRST, line = 3), spec)
		assertThat(specs.eventRequestSpecs()).containsExactly(spec)
		assertThat(deleted).isEmpty()
	}

	@Test
	fun `a breakpoint that is no longer wanted is deleted`() {
		val spec = setBreakpoint(FIRST, line = 3)
		val request = spec.resolved

		val kept = specs.retainBreakpoints(listOf(definition(FIRST, line = 4), definition(SECOND, line = 3)))

		assertThat(kept).isEmpty()
		assertThat(specs.eventRequestSpecs()).isEmpty()
		assertThat(deleted).containsExactly(request)
	}

	@Test
	fun `a breakpoint that waits for its class keeps waiting`() {
		val spec = newSpec(FIRST, line = 3).also(specs::addEagerlyResolve)

		val kept = specs.retainBreakpoints(listOf(definition(FIRST, line = 3)))

		assertThat(kept).containsExactly(definition(FIRST, line = 3), spec)
		assertThat(spec.prepareRequest).isSameInstanceAs(prepareRequest)
		assertThat(deleted).isEmpty()
	}

	@Test
	fun `a waiting breakpoint is set again when the name of its class was not known`() {
		newSpec(FIRST, line = 3, names = emptyList()).also(specs::addEagerlyResolve)

		val kept = specs.retainBreakpoints(listOf(definition(FIRST, line = 3)))

		assertThat(kept).isEmpty()
		assertThat(specs.eventRequestSpecs()).isEmpty()
		assertThat(deleted).containsExactly(prepareRequest)
	}

	@Test
	fun `a breakpoint that could not be set is set again`() {
		loadedClasses = { throw InternalException() }
		newSpec(FIRST, line = 3).also(specs::addEagerlyResolve)

		val kept = specs.retainBreakpoints(listOf(definition(FIRST, line = 3)))

		assertThat(kept).isEmpty()
		assertThat(specs.eventRequestSpecs()).isEmpty()
	}

	private fun setBreakpoint(
		source: Source,
		line: Int,
	): BreakpointSpec =
		newSpec(source, line).also {
			it.resolved = fake<BreakpointRequest>()
			specs.addEagerlyResolve(it)
		}

	/** As the adapter makes it: the IDE counts lines from 0, JDI from 1. */
	private fun newSpec(
		source: Source,
		line: Int,
		names: List<String> = listOf("com.example.Name"),
	) = specs.createBreakpoint(source, lineNumber = line + 1, qualifiedNames = names)

	private fun definition(
		source: Source,
		line: Int,
	) = PositionalBreakpoint(source = source, line = line)

	/** mockk can't make the JDI types. Methods without an [answer] return null. */
	private inline fun <reified T> fake(crossinline answer: (String, List<Any?>) -> Any? = { _, _ -> null }): T =
		Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
			when (method.name) {
				"equals" -> proxy === args[0]
				"hashCode" -> System.identityHashCode(proxy)
				"toString" -> T::class.java.simpleName
				else -> answer(method.name, args.orEmpty().toList())
			}
		} as T

	private companion object {
		val FIRST = Source(path = "/app/First.java", name = "First.java")
		val SECOND = Source(path = "/app/Second.java", name = "Second.java")
	}
}
