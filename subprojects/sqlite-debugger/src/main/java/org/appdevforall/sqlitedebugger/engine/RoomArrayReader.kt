package org.appdevforall.sqlitedebugger.engine

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** Reads the array that [RoomArrays] knows of. */
object RoomArrayReader {
	/**
	 * The array whose item this thread is storing with [sql], or null. Reads every item as Room does, with the adapter's own
	 * `bind`, which runs the app's type converters.
	 */
	fun current(sql: String): StatementArray? {
		val s = RoomArrays.state()
		val adapter = s.adapter ?: return null
		val source = s.items ?: return null
		val current = s.item
		val bound = s.bound
		// Room asks for the row id or the number of changes in between.
		val createQuery = method(adapter, "createQuery", 0) ?: return null
		if ((createQuery.invoke(adapter) as? String)?.trim() != sql.trim()) return null
		val items =
			when (source) {
				is Array<*> -> source.asList()

				is Collection<*> -> source

				// It may allow only one pass, which is Room's.
				else -> return null
			}
		val bind = method(adapter, "bind", 2) ?: return null
		val rows = ArrayList<StatementArray.Row>()
		var budget = StatementArray.MAX_BYTES
		var nonNull = 0
		var counted: Int? = null
		var found: Int? = null
		items.forEachIndexed { i, item ->
			if (item == null) return@forEachIndexed
			nonNull++
			if (item === current) {
				if (nonNull == bound) counted = i
				if (found == null) found = i
			}
			if (rows.size == StatementArray.MAX_ROWS || budget <= 0) return@forEachIndexed
			val values = valuesOf(adapter, bind, item) ?: return@forEachIndexed
			budget -= values.sumOf(::bytesOf)
			if (budget >= 0) rows += StatementArray.Row(i, values)
		}
		// A type converter that uses Room itself disturbs the count.
		return StatementArray(items.size, counted ?: found, rows)
	}

	/** Null if the item cannot be bound, as when the app's type converter throws. */
	private fun valuesOf(
		adapter: Any,
		bind: Method,
		item: Any,
	): List<Any?>? {
		val values = ArrayList<Any?>()
		val type = bind.parameterTypes[0]
		// Room's versions have two unlike types here. Both have only bind functions that take an index and at most a value.
		val statement =
			Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, called, args ->
				if (called.returnType == Void.TYPE && args?.firstOrNull() is Int && args.size <= 2) {
					val index = args[0] as Int - 1
					while (values.size <= index) values += null
					values[index] = StatementArray.valueOf(args.getOrNull(1))
				}
				defaultOf(called.returnType)
			}
		return try {
			bind.invoke(adapter, statement, item)
			values
		} catch (e: InvocationTargetException) {
			null
		}
	}

	private fun defaultOf(type: Class<*>): Any? =
		when (type) {
			Void.TYPE -> null
			Boolean::class.javaPrimitiveType -> false
			Int::class.javaPrimitiveType -> 0
			Long::class.javaPrimitiveType -> 0L
			Double::class.javaPrimitiveType -> 0.0
			Float::class.javaPrimitiveType -> 0f
			else -> null
		}

	/** As Room's own base class declares it: the generated subclass can have one for its item type beside it. */
	private fun method(
		adapter: Any,
		name: String,
		parameters: Int,
	): Method? =
		generateSequence<Class<*>>(adapter.javaClass) { it.superclass }
			.flatMap { it.declaredMethods.asSequence() }
			.filter { it.name == name && it.parameterTypes.size == parameters }
			.lastOrNull()
			?.apply { isAccessible = true }

	private fun bytesOf(value: Any?): Long =
		when (value) {
			is String -> value.length * 2L
			is ByteArray -> value.size.toLong()
			else -> 8L
		}
}
