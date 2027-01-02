package org.appdevforall.codeonthego.lsp.java.debug

import java.lang.reflect.Proxy
import java.util.Collections

/**
 * A [Proxy] fake of a JDI interface that records the methods called on it. A proxy, not a mock:
 * on a host JVM the `com.sun.jdi` types come from the `jdk.jdi` module, which mocking libraries
 * cannot subclass.
 *
 * @param answer The result of a call by method name and arguments; `null` falls back to the
 *   return type's default.
 */
internal class JdiFake<T : Any>(
	type: Class<T>,
	private val answer: (name: String, args: Array<out Any?>) -> Any? = { _, _ -> null },
) {
	private val calls = Collections.synchronizedList(mutableListOf<String>())

	val proxy: T =
		type.cast(
			Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
				when (method.name) {
					"equals" -> {
						proxy === args?.getOrNull(0)
					}

					"hashCode" -> {
						System.identityHashCode(proxy)
					}

					"toString" -> {
						"JdiFake(${type.simpleName})"
					}

					else -> {
						calls += method.name
						answer(method.name, args ?: emptyArray()) ?: defaultOf(method.returnType)
					}
				}
			},
		)

	// A synchronized list needs its lock held while it is traversed.
	fun count(name: String) = synchronized(calls) { calls.count { it == name } }

	private fun defaultOf(type: Class<*>): Any? =
		when (type) {
			java.lang.Boolean.TYPE -> false
			java.lang.Integer.TYPE -> 0
			java.lang.Long.TYPE -> 0L
			else -> null
		}

	companion object {
		inline fun <reified T : Any> of(noinline answer: (name: String, args: Array<out Any?>) -> Any? = { _, _ -> null }) =
			JdiFake(T::class.java, answer)
	}
}
