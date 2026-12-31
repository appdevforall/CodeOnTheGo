package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/** The array of items an app stores with one call of Room, which runs the same statement for each. */
class StatementArray(
	/** With the null items, which Room skips. */
	val size: Int,
	/** Which item the paused statement stores, from 0; null if that is not known, or if the user has left it none. */
	val index: Int?,
	/** The items in order, as the app has them; not those that are null, cannot be read or are past a limit. */
	val rows: List<Row>,
	/** How many items after the paused one [rows] leaves out, without null ones. */
	private val unread: Int = 0,
	/** Has the app store the array as it is now; null if it cannot be edited. See [apply]. */
	private val store: ((array: StatementArray, ran: Boolean) -> Unit)? = null,
	/** The user has edited it, at this pause or an earlier one. */
	val edited: Boolean = false,
	/** The place of the first of the [remaining] rows, or of the row before it. */
	private val place: Int? = index,
) {
	val editable get() = store != null && place != null

	/** No row is left for a statement that has not run, so it does not. */
	val skips get() = edited && index == null

	/** The rows not stored yet, with that of the paused statement unless it [ran]. */
	fun remaining(ran: Boolean): List<Row> {
		val from = place ?: return emptyList()
		return rows.filter { if (ran) it.index > from else it.index >= from }
	}

	/** With [new] in place of the [remaining] rows, whatever their [Row.index]. Null items and gaps are gone after the paused one. */
	fun withRemaining(
		ran: Boolean,
		new: List<Row>,
	): StatementArray {
		val from = checkNotNull(place)
		val next = if (ran) from + 1 else from
		return StatementArray(
			size = next + new.size + unread,
			index = if (ran || new.isNotEmpty()) from else null,
			rows = rows.filter { it.index < next } + new.mapIndexed { i, row -> Row(next + i, row.values, row.item) },
			unread = unread,
			store = store,
			edited = true,
			place = from,
		)
	}

	/** Of an [edited] array, for the statement that stores the row at [place]. */
	fun at(place: Int) = StatementArray(size, place, rows, unread, store, edited)

	/** With [args] as the values of the paused statement's row. */
	fun withArgs(args: List<Any?>): StatementArray {
		val at = rows.indexOfFirst { it.index == index }
		if (at < 0) return this
		val changed = rows.toMutableList().also { it[at] = Row(rows[at].index, args.map(::valueOf), rows[at].item) }
		return StatementArray(size, index, changed, unread, store, edited, place)
	}

	/** Has the app store the [remaining] rows in place of its own items. Call on its thread, in the paused statement's hook. */
	fun apply(ran: Boolean) = checkNotNull(store)(this, ran)

	class Row(
		/** The item's place in the array, from 0. */
		val index: Int,
		/** What its statement binds, as [valueOf] gives it. */
		val values: List<Any?>,
		/** Which of the app's items it is, from 1 and without the null ones; 0 if the user added it. */
		val item: Int = 0,
	)

	companion object {
		const val MAX_ROWS = 10_000

		/** Of all the [Row.values], roughly. */
		const val MAX_BYTES = 8L * 1024 * 1024

		/** Whether SQLite stores the same for both. */
		fun same(
			a: Any?,
			b: Any?,
		): Boolean {
			val (x, y) = valueOf(a) to valueOf(b)
			return if (x is ByteArray && y is ByteArray) x.contentEquals(y) else x == y
		}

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
				fill(connection, array.rows, columns, "$INDEX INTEGER PRIMARY KEY", deadlineMillis)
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
		internal val NO_ROWS = QueryLimits(maxRows = 1, maxTextBytes = 0, maxBlobBytes = 0, maxTotalBytes = 1)

		internal fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

		/** Makes the table and gives [rows] the ids 1, 2 and so on, unless [index], the definition of its first column, sets them. */
		internal fun fill(
			connection: ServerConnection,
			rows: List<StatementArray.Row>,
			columns: List<String>,
			index: String,
			deadlineMillis: Long,
		) {
			// No types: a value stays as the app binds it.
			val names = columns.joinToString("") { ", " + quoted(it) }
			connection.execute("CREATE TABLE $TABLE($index$names)", emptyList(), null, NO_ROWS, deadlineMillis)
			val width = columns.size + 1
			val row = List(width) { "?" }.joinToString(",", "(", ")")
			for (batch in rows.chunked(maxOf(1, MAX_VALUES / width))) {
				val values = batch.flatMap { r -> listOf<Any?>(r.index.toLong()) + List(columns.size) { r.values.getOrNull(it) } }
				val insert = "INSERT INTO $TABLE VALUES" + List(batch.size) { row }.joinToString(",")
				connection.execute(insert, values, null, NO_ROWS, deadlineMillis)
			}
		}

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

/** Runs a statement that changes the rows of a [StatementArray] not stored yet, in a table as [StatementArrayQuery]'s. */
class StatementArrayEditor(
	private val engine: DebugEngine,
) {
	class Result(
		/** In their new order. */
		val rows: List<StatementArray.Row>,
		/** How many rows the statement changed, inserted or deleted. */
		val changes: Long,
	)

	class TooLargeException : Exception()

	/**
	 * Gives what [sql] makes of [rows], sorted by [StatementArrayQuery.INDEX], which can be any number here: rows with the same
	 * one keep their order, new ones last, and rows without one go to the end.
	 *
	 * @throws DebugEngineException as [ServerConnection.execute] does.
	 * @throws TooLargeException if there are more rows than a [StatementArray] can have.
	 */
	fun edit(
		rows: List<StatementArray.Row>,
		columns: List<String>,
		sql: String,
		deadlineMillis: Long,
	): Result =
		engine.openServerConnection(":memory:", writable = true).use { connection ->
			val table = StatementArrayQuery.TABLE
			val index = StatementArrayQuery.INDEX
			// The names of the rowid that no column hides
			val id = checkNotNull(listOf("rowid", "_rowid_", "oid").find { name -> columns.none { it.equals(name, ignoreCase = true) } })

			fun run(statement: String) = connection.execute(statement, emptyList(), null, StatementArrayQuery.NO_ROWS, deadlineMillis)
			StatementArrayQuery.fill(connection, rows, columns, index, deadlineMillis)
			// SQLite can give a new row the id of a deleted one.
			run("CREATE TABLE $DELETED(id)")
			run("CREATE TRIGGER on_delete AFTER DELETE ON $table BEGIN INSERT INTO $DELETED VALUES(old.$id); END")
			val changes = run(sql).changes
			val names = columns.joinToString("") { ", " + StatementArrayQuery.quoted(it) }
			val own = "$id BETWEEN 1 AND ${rows.size} AND $id NOT IN (SELECT id FROM $DELETED)"
			val result =
				connection.query(
					"SELECT CASE WHEN $own THEN $id ELSE 0 END$names FROM $table ORDER BY $index IS NULL, $index, $id",
					emptyList(),
					null,
					0,
					LIMITS,
					deadlineMillis,
				)
			if (result.hasMore || result.truncatedCells > 0) throw TooLargeException()
			val edited =
				result.rows.map { row ->
					val from = (row[0] as Long).toInt()
					StatementArray.Row(0, row.drop(1), if (from == 0) 0 else rows[from - 1].item)
				}
			Result(edited, changes)
		}

	private companion object {
		const val DELETED = "deleted_rows"
		val BYTES = (2 * StatementArray.MAX_BYTES).toInt()
		val LIMITS = QueryLimits(StatementArray.MAX_ROWS, BYTES, BYTES, BYTES)
	}
}
