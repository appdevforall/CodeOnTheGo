package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/** Evaluates a [StatementExpression] on the app's own connection, so that it has the app's SQL functions. `sqlite3` is as in [AppLocks]. */
interface ExpressionSql {
	/**
	 * Whether [sql], which is [StatementExpression.sql], is true with [args]. Runs before the app's statement, on its thread.
	 *
	 * @throws DebugEngineException also if it uses a table, and after [interrupter]'s function.
	 */
	fun evaluate(
		sqlite3: Long,
		sql: String,
		args: List<Any?>,
	): Boolean

	/** Call it on the app's thread before [evaluate]. The function it returns ends that from another thread, if it is in SQLite or sqlite-js. */
	fun interrupter(sqlite3: Long): () -> Unit

	/** What a table's column was declared as; null if nothing, or if there is no such table, as for a view. */
	fun columnType(
		sqlite3: Long,
		table: String,
		column: String,
	): String?
}

object NativeExpressionSql : ExpressionSql {
	override fun evaluate(
		sqlite3: Long,
		sql: String,
		args: List<Any?>,
	): Boolean = NativeBridge.evaluate(sqlite3, sql, args.toTypedArray())

	override fun interrupter(sqlite3: Long): () -> Unit {
		// Not one that an app's statement runs inside, as from an SQL function: that would end the app's statement too.
		val canInterrupt = !NativeBridge.running(sqlite3)
		return { if (canInterrupt) NativeBridge.interruptApp(sqlite3) }
	}

	override fun columnType(
		sqlite3: Long,
		table: String,
		column: String,
	) = NativeBridge.columnType(sqlite3, table.toByteArray(Charsets.UTF_8), column.toByteArray(Charsets.UTF_8))
}

/**
 * An SQL expression on the values a statement binds (ADFA-7872), such as `:price > 100 AND length(?2) < 5`. `?2` is the second value,
 * `:price` the first one that is stored in or compared with a column price. It can call SQL functions, and uses no table.
 */
class StatementExpression private constructor(
	val text: String,
	/** A SELECT of 1 or 0, with a numbered parameter for each of [values]. */
	val sql: String,
	val values: List<Value>,
) {
	sealed interface Value {
		/** Counted from 0. */
		data class Position(
			val index: Int,
		) : Value

		data class Column(
			val name: String,
		) : Value
	}

	/** The names in it that must be columns. */
	val columns get() = values.filterIsInstance<Value.Column>().map { it.name }

	/**
	 * The values to evaluate it with for a statement that binds [args], or null if the statement lacks one: then the expression is not
	 * met, or `:price IS NULL` would be by every statement without a price.
	 *
	 * @param columns the column of each of [args].
	 * @param typeOf as [ExpressionSql.columnType].
	 */
	fun bind(
		args: List<Any?>,
		columns: () -> List<ParameterColumn?>,
		typeOf: (ParameterColumn) -> String?,
	): List<Any?>? =
		values.map { value ->
			when (value) {
				is Value.Position -> {
					if (value.index >= args.size) return null
					asBound(args[value.index])
				}

				is Value.Column -> {
					val known = columns()
					val index = known.indexOfFirst { it?.column.equals(value.name, ignoreCase = true) }
					if (index < 0) return null
					asStored(asBound(args[index]), typeOf(known[index]!!))
				}
			}
		}

	companion object {
		private const val MAX_PARAMETER = 32766

		/** SQLite's own test for a number in text (`applyNumericAffinity`), which knows no hexadecimal, NaN or Infinity. */
		private val NUMBER = Regex("[ \\t\\n\\u000b\\f\\r]*[+-]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+-]?[0-9]+)?[ \\t\\n\\u000b\\f\\r]*")

		/** @throws IllegalArgumentException with the rest of a sentence that begins with what the expression is. */
		fun parse(text: String): StatementExpression {
			require(text.isNotBlank()) { "is blank." }
			val words = ParameterFragments.words(text)
			require(";" !in words) { "must be one expression, without a semicolon." }
			require("SELECT" !in words && "VALUES" !in words) { "cannot use a table or a subquery. ?1 is the statement's first value." }
			val values = LinkedHashMap<Value, Int>()
			val sql = StringBuilder("SELECT (")
			var end = 0
			for (place in ParameterFragments.places(text)) {
				val parameter = text.substring(place)
				val value =
					if (parameter[0] == '?') {
						val number = parameter.drop(1).toIntOrNull()
						require(
							number != null && number in 1..MAX_PARAMETER,
						) { "has $parameter: write ?1 for the statement's first value, ?2 for the second." }
						Value.Position(number - 1)
					} else {
						Value.Column(parameter.drop(1))
					}
				sql.append(text, end, place.first).append('?').append(values.getOrPut(value) { values.size + 1 })
				end = place.last + 1
			}
			// On a new line, as it can end in a -- comment.
			sql.append(text, end, text.length).append("\n) IS TRUE")
			return StatementExpression(text, sql.toString(), values.keys.toList())
		}

		/** [value] as requery's SQLiteConnection binds it. */
		internal fun asBound(value: Any?): Any? =
			when (value) {
				null, is String, is ByteArray -> value
				is Long, is Int, is Short, is Byte -> (value as Number).toLong()
				is Float, is Double -> (value as Number).toDouble()
				is Boolean -> if (value) 1L else 0L
				else -> value.toString()
			}

		/**
		 * [value] as SQLite compares it with, or stores it in, a column declared as [type]. An app that uses query() or rawQuery() binds
		 * every number as text, and without a column '9' is more than any number.
		 */
		internal fun asStored(
			value: Any?,
			type: String?,
		): Any? {
			val name = type?.uppercase(Locale.ROOT) ?: return value
			val isText = "INT" !in name && ("CHAR" in name || "CLOB" in name || "TEXT" in name)
			if (isText) return if (value is Long) value.toString() else value
			if ("INT" !in name && "BLOB" in name) return value
			if (value !is String || !NUMBER.matches(value)) return value
			val number = value.trim()
			return number.toLongOrNull() ?: number.toDouble()
		}
	}
}

/** Compiles a [StatementExpression] in an empty database, to tell the user of a mistake at once. */
class ExpressionCheck(
	private val engine: DebugEngine,
	private val clock: () -> Long = System::currentTimeMillis,
) {
	class Result(
		/** Why it can never be evaluated. */
		val error: String? = null,
		/** What only the app's own connection can tell. */
		val warning: String? = null,
	)

	fun check(expression: StatementExpression): Result {
		val message =
			try {
				engine.openServerConnection(":memory:", writable = true).use {
					it.query("EXPLAIN ${expression.sql}", expression.values.map { null }, null, 0, LIMITS, clock() + LIMIT_MS)
				}
				return Result()
			} catch (e: DebugEngineException) {
				// Any other says nothing about the expression, as when the app has opened no database yet.
				if (e.sqliteCode and 0xff !=
					DebugEngineException.SQLITE_ERROR
				) {
					return Result(warning = "The expression could not be checked: ${e.message}.")
				}
				e.message.orEmpty()
			}
		val missing = APP_MAKES.find { message.startsWith(it) }
		if (missing != null) {
			return Result(
				warning =
					"SQLite itself answers \"$message\". That is fine if the app registers it on its connections. " +
						"If it does not, expression_error in list_breakpoints will say so.",
			)
		}
		val column = message.substringAfter("no such column: ", "")
		val hint =
			when {
				column.isNotEmpty() -> ". Write :name for the value that goes with column name, ?1 for the first value, 'text' for text"
				message.startsWith("no such table") -> ". It cannot use a table"
				else -> ""
			}
		return Result(error = "expression cannot be evaluated: $message$hint.")
	}

	private companion object {
		const val LIMIT_MS = 5_000L
		val LIMITS = QueryLimits(maxRows = 1, maxTextBytes = 16, maxBlobBytes = 0, maxTotalBytes = 1024)

		/** SQLite's messages for what an app can add to its own connections. */
		val APP_MAKES = listOf("no such function: ", "no such collation sequence: ")
	}
}
