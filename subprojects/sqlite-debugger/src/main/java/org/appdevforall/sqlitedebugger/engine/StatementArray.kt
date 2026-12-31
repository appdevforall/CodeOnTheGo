package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/** The array of items an app stores with one call of Room, which runs the same statement for each. */
class StatementArray(
	/** With the null items, which Room skips. */
	val size: Int,
	/** Which item the paused statement stores, from 0; null if that is not known. */
	val index: Int?,
	/** The items in order, as the app has them; not those that are null, cannot be read or are past a limit. */
	val rows: List<Row>,
) {
	class Row(
		/** The item's place in the array, from 0. */
		val index: Int,
		/** What its statement binds, as [valueOf] gives it. */
		val values: List<Any?>,
	)

	companion object {
		const val MAX_ROWS = 10_000

		/** Of all the [Row.values], roughly. */
		const val MAX_BYTES = 8L * 1024 * 1024

		/** What SQLite binds for [arg]: requery takes any object (`SQLiteConnection.bindArguments`). */
		fun valueOf(arg: Any?): Any? =
			when (arg) {
				null, is ByteArray, is Long, is Double -> arg
				is Float -> arg.toDouble()
				is Int, is Short, is Byte -> (arg as Number).toLong()
				is Boolean -> if (arg) 1L else 0L
				else -> arg.toString()
			}
	}
}

/**
 * Runs a query on the [PausedStatement.array] of a paused statement: puts the rows into a table of a new in-memory database,
 * which is gone when [query] returns. The app's own database is not used, so it can be locked.
 */
class StatementArrayQuery(
	private val engine: DebugEngine,
) {
	/**
	 * @param onConnection called with the connection, for the time the query runs, so that another thread can interrupt it.
	 * @throws DebugEngineException as [ServerConnection.query] does.
	 * @throws IllegalArgumentException if a row has more than [MAX_COLUMNS] values.
	 */
	fun query(
		array: StatementArray,
		columns: List<String>,
		sql: String,
		offset: Long,
		limits: QueryLimits,
		deadlineMillis: Long,
		onConnection: (ServerConnection, () -> QueryResult) -> QueryResult = { _, block -> block() },
	): QueryResult {
		require(columns.size <= MAX_COLUMNS) { "${columns.size} columns" }
		return engine.openServerConnection(":memory:", writable = true).use { connection ->
			onConnection(connection) {
				// No types: a value stays as the app binds it.
				val names = columns.joinToString("") { ", " + quoted(it) }
				connection.execute("CREATE TABLE $TABLE($INDEX INTEGER PRIMARY KEY$names)", emptyList(), null, NO_ROWS, deadlineMillis)
				val width = columns.size + 1
				val row = List(width) { "?" }.joinToString(",", "(", ")")
				for (batch in array.rows.chunked(maxOf(1, MAX_VALUES / width))) {
					val values = batch.flatMap { r -> listOf<Any?>(r.index.toLong()) + List(columns.size) { r.values.getOrNull(it) } }
					val insert = "INSERT INTO $TABLE VALUES" + List(batch.size) { row }.joinToString(",")
					connection.execute(insert, values, null, NO_ROWS, deadlineMillis)
				}
				connection.query(sql, emptyList(), null, offset, limits, deadlineMillis)
			}
		}
	}

	companion object {
		const val TABLE = "array"

		/** The first column: [StatementArray.Row.index]. */
		const val INDEX = "array_index"

		/** SQLite allows 2000 with [INDEX]. */
		const val MAX_COLUMNS = 1999

		private const val MAX_VALUES = 2000
		private val NO_ROWS = QueryLimits(maxRows = 1, maxTextBytes = 0, maxBlobBytes = 0, maxTotalBytes = 1)

		private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

		/**
		 * The table's columns after [INDEX], one for each value of [statement]: the column it goes with, else `arg_` and its
		 * index. A name that is there already, as in `SET id = ? WHERE id = ?`, gets `_2`, `_3` and so on.
		 */
		fun columnsOf(statement: PausedStatement): List<String> {
			val taken = hashSetOf(INDEX)
			return List(statement.argCount) { i ->
				val name = statement.argColumns.getOrNull(i)?.column ?: "arg_$i"
				generateSequence(1) { it + 1 }
					.map { if (it == 1) name else "${name}_$it" }
					.first { taken.add(it.lowercase(Locale.ROOT)) }
			}
		}
	}
}
