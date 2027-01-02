package org.appdevforall.codeonthego.lsp.java.debug

import java.lang.reflect.Proxy

/** A JDI object that has only [answers]. MockK cannot make one: the JDK does not open that package. */
internal inline fun <reified T : Any> fake(vararg answers: Pair<String, () -> Any?>): T {
	val byName = answers.toMap()
	return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, args ->
		when {
			method.name in byName -> byName.getValue(method.name)()
			method.name == "equals" -> self === args[0]
			method.name == "hashCode" -> System.identityHashCode(self)
			method.name == "toString" -> "fake ${T::class.java.simpleName}"
			method.returnType == Boolean::class.javaPrimitiveType -> false
			else -> null
		}
	} as T
}
