package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.engine.AppConnection
import org.appdevforall.sqlitedebugger.engine.DebugEngine
import org.appdevforall.sqlitedebugger.engine.DebugEngineException
import org.appdevforall.sqlitedebugger.engine.Event
import org.appdevforall.sqlitedebugger.engine.EventKind
import org.appdevforall.sqlitedebugger.engine.QueryLimits
import org.appdevforall.sqlitedebugger.engine.QueryResult
import org.appdevforall.sqlitedebugger.engine.ServerConnection
import org.appdevforall.sqlitedebugger.engine.StatementCounters
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The debugger's MCP tools. All but execute are read-only: they open server connections through
 * [engine] with `writable = false`, so SQLite's authorizer refuses a write whatever SQL a client
 * sends. execute (ADFA-7298) runs one statement that writes on a separate writable connection, in
 * autocommit; on both, the authorizer refuses transactions, the PRAGMAs that would reach the
 * app's own connections and every PRAGMA that sets a value (user_version on the writable one excepted).
 * Read-only was a guard against accidents, not a security boundary (ADFA-7131, D11); the client decides
 * which tools to allow. A tool
 * names a database by the path one of the app's own connections has open; any other path is
 * refused before the engine is called (opening a file Android's SQLite has open, with the
 * extension's SQLite, can corrupt it).
 *
 * One lock guards the cached server connections and every query, so statements run one at a time:
 * a slow query (up to [DEADLINE_MS]) makes the others wait. That is accepted: the debugger serves
 * one agent, and a connection per call would open the app's file many times over. The tools that run
 * no SQL (list_databases, list_connections, get_events) don't take it, so they answer while a query
 * runs. The time limit belongs to the POST ([McpProtocol] passes it in): it starts when the POST is
 * handled and is shared by every call of a batch, so waits for the lock count and the server gives up
 * before the client does; a call that waited at least half the limit says so in its error. A call
 * that starts after the limit fails at once, as the engine refuses to start a query past its deadline.
 * When the client stops waiting (the call's [McpCancel] fires), a call waiting for the lock gives up and
 * a running statement or index analysis is interrupted, so the next call need not wait for a result
 * nobody will read; execute's write, once started, runs to its end. A tool that keeps one part's failure
 * as text (get_stats, get_template_variables) still ends on a cancel.
 */
class DatabaseTools internal constructor(
	private val engine: DebugEngine,
	/** The app's database folder, to list files no connection has opened; null on the JVM. */
	private val databaseDir: File?,
	private val clock: () -> Long,
	private val idleScheduler: IdleScheduler,
	/**
	 * get_template_variables' app and device objects, read on each call (the locale can change); null on the JVM.
	 * Called outside the lock, so it must be quick and thread-safe.
	 */
	private val environment: () -> JSONObject? = { null },
	/** One line per tool call: its name, timings and outcome. Never given SQL, arguments or results. */
	private val log: (String) -> Unit = {},
) {
	constructor(
		engine: DebugEngine,
		databaseDir: File? = null,
		clock: () -> Long = System::currentTimeMillis,
		environment: () -> JSONObject? = { null },
		log: (String) -> Unit = {},
	) : this(engine, databaseDir, clock, TimerIdleScheduler(), environment, log)

	companion object {
		const val DEFAULT_MAX_ROWS = 100
		const val MAX_ROWS = 1000
		const val MAX_TEXT_BYTES = 4096
		const val MAX_BLOB_BYTES = 1024

		/** get_schema's limit on a CREATE statement, well above [MAX_TEXT_BYTES]. */
		const val MAX_SCHEMA_SQL_BYTES = 65536

		/** explain_query_plan's limit on a parse tree; a statement of a few lines has 1 to 5 KiB. */
		const val MAX_TREE_BYTES = 65536

		/**
		 * The most cell bytes one tool result holds (the engine's `maxTotalBytes`); the rest is paged. The first
		 * row always comes back whole, so one wider row passes it: in query, up to 2000 columns (SQLite's default
		 * SQLITE_MAX_COLUMN, which requery keeps) of [MAX_TEXT_BYTES] each, about 7.8 MiB.
		 */
		const val MAX_TOTAL_BYTES = 4 * 1024 * 1024

		/**
		 * The time limit of a POST, from when it is handled, waits for the lock included and shared by every call
		 * of a batch: below the client's 60 s limit, so a query never holds the lock after the client has stopped
		 * waiting. A call made outside a POST that sets a limit starts its own.
		 */
		const val DEADLINE_MS = 50_000L
		private const val DEADLINE_SECONDS = DEADLINE_MS / 1000
		const val EVENT_BATCH_BYTES = 256 * 1024
		const val MAX_TABLES_FOR_COUNTS = 10

		/** get_template_variables' limit on each list it reads (tables, columns, index columns, foreign key columns). */
		const val MAX_TEMPLATE_ROWS = 20_000

		/** Databases a library creates, by file name, and the library. */
		val LIBRARY_DATABASES = mapOf("androidx.work.workdb" to "androidx.work")

		/** The prefix of the triggers Room keeps an external-content FTS table in step with. */
		const val ROOM_FTS_SYNC_PREFIX = "room_fts_content_sync_"

		/** What get_template_variables says of a database it did not read because the call's time limit had passed. */
		const val TIME_LIMIT_SKIP = "not read: the call's time limit passed before this database"

		/** The tables Room's runtime creates itself (room-runtime 2.8.4: RoomMasterTable, InvalidationTracker); an app's `room_*` is not one. */
		val ROOM_OWN_TABLES = setOf("room_master_table", "room_table_modification_log")
		private val FTS_MODULES = setOf("fts3", "fts4", "fts5")

		/** Bound values stop being recorded this long after the last get_events call. */
		const val EVENTS_IDLE_MS = 60_000L

		/** How often a call waiting for the lock checks whether it was cancelled or ran out of time. */
		private const val LOCK_POLL_MS = 50L

		/**
		 * export's limit on one TEXT or BLOB value: higher than query's, as a cut value is wrong data in an export. A
		 * result of many columns gets less, so that one row (always returned whole) stays within [MAX_TOTAL_BYTES]:
		 * [MAX_TOTAL_BYTES] / columns, but never below [MAX_TEXT_BYTES].
		 */
		const val EXPORT_VALUE_BYTES = 64 * 1024

		/** dump's limit on one statement, a single TEXT cell; a longer one is cut and listed in truncated_statements. */
		const val DUMP_STATEMENT_BYTES = MAX_TOTAL_BYTES

		/**
		 * dump's quote() calls per parenthesised group. A group's chain of || nests about twice this deep, and
		 * SQLite's limit is 1000; 2000 columns, SQLite's most, make 20 groups.
		 */
		const val DUMP_COLUMN_GROUP = 100

		/**
		 * The longest next_cursor dump returns, as a JSON string: the agent sends it back in a request McpHttp refuses past
		 * MAX_BODY_BYTES, and the rest of the request (the JSON-RPC envelope, database path, table name) needs room too.
		 */
		const val DUMP_MAX_CURSOR_CHARS = McpHttp.MAX_BODY_BYTES - 64 * 1024

		private const val DUMP_SCHEMA_CHANGED = "The schema changed since this cursor was made; start the dump again without cursor."

		/** SQLite's highest possible column limit (SQLITE_MAX_COLUMN can be raised to 32767, and no further). */
		const val MAX_TABLE_COLUMNS = 32767

		/** get_events' row recording: rows per statement, bytes per TEXT or BLOB value, and bytes per row. */
		const val EVENT_ROWS_PER_STATEMENT = 10
		const val EVENT_VALUE_BYTES = 256
		const val EVENT_ROW_BYTES = 4096

		private const val MAX_SAFE_INTEGER = 9007199254740992L // 2^53
		private val SIDE_FILE_SUFFIXES = listOf("-wal", "-shm", "-journal")

		const val PAGING_NOTE = "Paging re-runs the query for each page, so a later page can differ if the data changed."

		/** How a cell is written, said by the two tools that use it, query and get_events. */
		const val VALUES_NOTE =
			"A NULL is JSON null; a BLOB is {hex, bytes, truncated}; an integer beyond 2^53 is a decimal string, and a " +
				"NaN or infinite REAL is the string \"NaN\", \"Infinity\" or \"-Infinity\". storage_classes gives each row's " +
				"SQLite storage classes, one letter per column: i INTEGER, r REAL, t TEXT, b BLOB, n NULL (JSON writes a REAL " +
				"such as 2.0 as 2)."

		/** Said by the tools that return cells whose TEXT and BLOB values the server can cut. */
		private const val CUT_CELLS_NOTE =
			"truncated_cells counts the cut cells and truncated_cell_indexes lists each as [row, column], both from 0 and " +
				"the row relative to the rows returned; a TEXT cell has no marker of its own, and a cut BLOB is in the list too " +
				"(it also has truncated true)."

		/**
		 * Said by every tool that runs a statement. The limit itself is enforced in C (SQLITEDBG_SERVER_NON_WAL_MS in
		 * sqlitedbg.h, which says why); this text must follow it.
		 */
		const val NON_WAL_NOTE =
			"On a database that is not in WAL mode a statement is stopped after 1.5 s of holding its lock (best effort; a wait " +
				"of up to 3 s for the app's lock is not counted), so a long read does not block the app's own writes; use a " +
				"narrower query or a LIMIT. A database in WAL mode has no such limit (the $DEADLINE_SECONDS s limit applies, also " +
				"best effort)."

		/**
		 * Said by execute. The limit is the same C constant as [NON_WAL_NOTE]'s (sqlitedbg.h), applied to every write
		 * whatever the journal mode: a write holds the database's write lock, which the app's own writes wait for.
		 */
		const val WRITE_NOTE =
			"A statement is stopped and rolled back after 1.5 s of holding the database's write lock, waiting to commit " +
				"included (best effort; a wait of up to 3 s for the app's lock before that is not counted), in every journal " +
				"mode, so a long write does not make the app's own writes fail; change fewer rows per call."

		/**
		 * Said by execute: the rollbacks above are SQLite's and the limits are best effort, so an error is not always a
		 * proof that nothing changed.
		 */
		const val COMMIT_UNCERTAIN_NOTE =
			"Limits are best effort: a write cut at the row or size limit is committed in full, and an out-of-memory " +
				"failure while building the result after the write finished can leave it committed, in which case the error " +
				"says whether it was; if an error does not say the write was rolled back, check the data before repeating it."

		/** Said by execute's description: the first write to a Room database is refused until acknowledged (ADFA-7299). */
		const val ROOM_DESCRIPTION =
			"The first write to a Room database (one with room_master_table) is refused with a warning until it is sent again " +
				"with acknowledge_room true; later writes to it run without asking until the app restarts."

		/**
		 * Why a write to a Room database waits for acknowledge_room. Room records changes with TEMP triggers on its own
		 * connection, which a write on the server's connection does not fire, and the debugger must not change how the app
		 * behaves, so it does not make Room refresh (ADFA-7131, D6).
		 */
		const val ROOM_WARNING =
			"Nothing was run: this is a Room database. Room learns about changes through triggers on its own connection, so it " +
				"will not see a write from the debugger. Screens that observe this data (Flow, LiveData, Paging, " +
				"InvalidationTracker) can show stale data, and the app's caches can keep old values, until the app queries again " +
				"or restarts. Tell the user this; to write anyway, call execute again with acknowledge_room true. Later writes to " +
				"this database then run without asking until the app restarts."

		private const val READ_PRAGMAS_NOTE =
			"table_info, table_xinfo, table_list, index_info, index_xinfo, index_list, foreign_key_list, " +
				"foreign_key_check, integrity_check or quick_check (no setting can be changed)"

		/** Server connections never load what the app registers on its own connections (see the README). */
		private const val APP_FUNCTIONS_NOTE =
			"Functions the app adds to its own connections, such as sqlite-js's stored JavaScript functions, do not exist " +
				"here (\"no such function\", also through a view)"

		/** A SQLite value as JSON: org.json throws on NaN and infinities, and JSON numbers lose integers past 2^53. */
		fun encodeValue(
			value: Any?,
			truncated: Boolean = false,
		): Any =
			when (value) {
				null -> {
					JSONObject.NULL
				}

				is Long -> {
					encodeLong(value)
				}

				is Int -> {
					value.toLong()
				}

				is Double -> {
					when {
						value.isNaN() -> "NaN"
						value == Double.POSITIVE_INFINITY -> "Infinity"
						value == Double.NEGATIVE_INFINITY -> "-Infinity"
						else -> value
					}
				}

				is String -> {
					value
				}

				is ByteArray -> {
					JSONObject()
						.put("hex", hex(value))
						.put("bytes", value.size)
						.put("truncated", truncated)
				}

				else -> {
					value.toString()
				}
			}

		private val HEX_DIGITS = "0123456789abcdef".toCharArray()

		fun hex(bytes: ByteArray): String {
			val out = CharArray(bytes.size * 2)
			bytes.forEachIndexed { i, b ->
				out[i * 2] = HEX_DIGITS[(b.toInt() shr 4) and 0xf]
				out[i * 2 + 1] = HEX_DIGITS[b.toInt() and 0xf]
			}
			return String(out)
		}

		/** One letter per value: i INTEGER, r REAL, t TEXT, b BLOB, n NULL (see [VALUES_NOTE]). */
		fun storageClasses(values: List<Any?>): String =
			values.joinToString("") {
				when (it) {
					null -> "n"
					is Long, is Int -> "i"
					is Double -> "r"
					is ByteArray -> "b"
					else -> "t"
				}
			}

		fun encodeLong(value: Long): Any = if (value > MAX_SAFE_INTEGER || value < -MAX_SAFE_INTEGER) value.toString() else value

		fun quoteIdentifier(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
	}

	/** Guards [serverConnections] and every statement: see the class comment. */
	private val lock = ReentrantLock()
	private val serverConnections = HashMap<String, CachedConnection>()

	/** execute's connections, apart from the read-only ones, so a read never runs where writes are allowed. */
	private val writableConnections = HashMap<String, CachedConnection>()

	/**
	 * Room databases execute may write to without asking again (ADFA-7299): acknowledged once with
	 * `acknowledge_room` in this server process. Guarded by [lock].
	 */
	private val roomAcknowledged = HashSet<String>()

	/** The connection whose statement is running, for [onServerStopped] to interrupt. */
	@Volatile private var runningConnection: ServerConnection? = null

	/**
	 * Set while [onServerStopped] runs: a statement about to start fails instead, as one already running is
	 * interrupted. Set before [runningConnection] is read, and read after it is set, so one of the two sees the other.
	 */
	@Volatile private var stopping = false

	/**
	 * Guards the idle-client state below, apart from [lock] so get_events and the idle timer never wait for a
	 * query. The engine's setClientConnected and setRowCapture are atomic stores, safe while a statement runs.
	 */
	private val stateLock = Any()
	private var clientConnected = false
	private var rowCapture = false
	private var lastEventsCallMs = 0L
	private var cancelIdleCheck: (() -> Unit)? = null
	private var idleCheckGeneration = 0

	/** A server connection and the ids of the app connections to its path when it was opened. */
	private class CachedConnection(
		val connection: ServerConnection,
		val appConnectionIds: Set<Long>,
	)

	/**
	 * One tool call: its deadline, the POST's (or its own when none was set), the time it has spent waiting
	 * for [lock], and its [cancel].
	 */
	private inner class Call(
		postDeadline: Long?,
		val cancel: McpCancel,
	) {
		val deadline = postDeadline ?: (clock() + DEADLINE_MS)
		var waitedMs = 0L

		/**
		 * [ReentrantLock.tryLock] for one poll; a thread interrupt is a cancel, with the flag kept for the caller.
		 * [before] is when the wait began, so the wait is counted on that exit too.
		 */
		private fun tryLockOrCancel(before: Long): Boolean =
			try {
				lock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				waitedMs += clock() - before
				throw cancelledError()
			}

		/** Runs [block] holding [lock]. Gives up waiting for it when the call is cancelled or its time is up. */
		fun <T> locked(block: () -> T): T {
			val before = clock()
			if (cancel.cancelled) throw cancelledError()
			while (!tryLockOrCancel(before)) {
				if (cancel.cancelled) {
					waitedMs += clock() - before
					throw cancelledError()
				}
				if (clock() >= deadline) {
					// The same error as the engine's for a query that starts past its deadline.
					waitedMs += clock() - before
					val message = "the time limit passed before the query started"
					val details = sqliteCodeDetails(DebugEngineException.SQLITE_INTERRUPT)
					throw if (waitedMs * 2 >= DEADLINE_MS) waitedTooLong(message, waitedMs, details) else McpToolError(message, details)
				}
			}
			try {
				waitedMs += clock() - before
				return block()
			} finally {
				lock.unlock()
			}
		}
	}

	/**
	 * A cancel or a server stop: it ends the whole call, where a tool that reads several things keeps one
	 * failure as that part's text and goes on.
	 */
	private fun endsCall(e: McpToolError) = e.details?.optBoolean("cancelled") == true || e.details?.optBoolean("server_stopping") == true

	private fun stoppingError() =
		McpToolError(
			"The call was stopped: the server is stopping.",
			sqliteCodeDetails(DebugEngineException.SQLITE_INTERRUPT).put("server_stopping", true),
		)

	private fun cancelledError() =
		McpToolError(
			"The call was cancelled: the client stopped waiting for it.",
			sqliteCodeDetails(DebugEngineException.SQLITE_INTERRUPT).put("cancelled", true),
		)

	private fun sqliteCodeDetails(code: Int) = JSONObject().put("sqlite_code", code)

	/** The time-limit error of a call that spent at least half its limit waiting for [lock], for the agent to retry. */
	private fun waitedTooLong(
		message: String,
		waited: Long,
		details: JSONObject?,
	) = McpToolError(
		"$message (this call waited ${waited / 1000.0} s of its ${DEADLINE_MS / 1000} s for another tool " +
			"call to finish; tool calls run one at a time, so retry it)",
		details,
	)

	/** Closes the server connections and tells the engine no client is watching. Call when the server stops. */
	fun onServerStopped() {
		// Stops a running statement first, so this doesn't wait for it.
		stopping = true
		runningConnection?.interrupt()
		lock.lock()
		try {
			for (cache in listOf(serverConnections, writableConnections)) {
				cache.values.forEach { runCatching { it.connection.close() } }
				cache.clear()
			}
		} finally {
			stopping = false
			lock.unlock()
		}
		synchronized(stateLock) {
			cancelPendingIdleCheck()
			if (clientConnected) {
				clientConnected = false
				engine.setClientConnected(false)
			}
			setRowCaptureLocked(false)
		}
	}

	/** Row recording costs the app time on every row it reads, so it is on only while a get_events client asks for rows. [stateLock] held. */
	private fun setRowCaptureLocked(on: Boolean) {
		if (on == rowCapture) return
		rowCapture = on
		if (on) engine.setRowCapture(EVENT_ROWS_PER_STATEMENT, EVENT_VALUE_BYTES, EVENT_ROW_BYTES) else engine.setRowCapture(0, 0, 0)
	}

	/**
	 * Stops recording bound values once [EVENTS_IDLE_MS] have passed since the last get_events call:
	 * expanding every statement costs memory, and nobody is reading. Checked on every tool call and
	 * by a timer, so it also happens when no call comes.
	 */
	fun expireIdleClient() = synchronized(stateLock) { expireIdleClientLocked() }

	private fun expireIdleClientLocked() {
		if (clientConnected && clock() - lastEventsCallMs >= EVENTS_IDLE_MS) {
			clientConnected = false
			engine.setClientConnected(false)
			setRowCaptureLocked(false)
		}
	}

	/** Cancels the pending check, and a check already running no longer reschedules. [stateLock] held. */
	private fun cancelPendingIdleCheck() {
		idleCheckGeneration++
		cancelIdleCheck?.invoke()
		cancelIdleCheck = null
	}

	/** At most one check is pending: each one cancels the one before it. [stateLock] held. */
	private fun scheduleIdleCheck() {
		cancelPendingIdleCheck()
		val generation = idleCheckGeneration
		cancelIdleCheck =
			idleScheduler.schedule(EVENTS_IDLE_MS / 4) {
				expireIdleClient()
				synchronized(stateLock) {
					if (clientConnected && idleCheckGeneration == generation) scheduleIdleCheck()
				}
			}
	}

	fun tools(): List<McpTool> =
		listOf(
			tool(
				"list_databases",
				"List databases",
				"Lists the app's databases: each one an app connection has open (available), and the files in the app's database folder " +
					"that none has opened (not available: not inspectable until the app opens them).",
			) { _, _ -> listDatabases() },
			tool(
				"list_connections",
				"List connections",
				"Lists the app's open SQLite connections (not yet freed by SQLite), oldest first.",
			) { _, _ -> listConnections() },
			tool(
				"get_schema",
				"Get schema",
				"Returns the tables, indexes, views and triggers of a database, with their CREATE statements, from sqlite_master. " +
					"A CREATE statement is cut at ${MAX_SCHEMA_SQL_BYTES / 1024} KiB: its entry then has truncated true, and " +
					"truncated_cells counts the cut values (there is no truncated_cell_indexes: the entry says which). " +
					"The top-level truncated is true when anything was cut or entries were left " +
					"out: past the first $MAX_ROWS, or past about ${MAX_TOTAL_BYTES / (1024 * 1024)} MiB of cell bytes (about " +
					"${MAX_TOTAL_BYTES / MAX_SCHEMA_SQL_BYTES} statements of ${MAX_SCHEMA_SQL_BYTES / 1024} KiB). There is no offset: " +
					"to read the rest, page through sqlite_master with query (ORDER BY type, name, the order get_schema uses), " +
					"and read a statement longer than its $MAX_TEXT_BYTES-byte TEXT limit in parts with substr " +
					"(it counts characters, not bytes). $NON_WAL_NOTE",
				databaseSchema(),
			) { call, args -> getSchema(call, args) },
			tool(
				"query",
				"Run a query",
				"Runs one read-only SQL statement, also EXPLAIN QUERY PLAN (why it is slow), PRAGMA integrity_check and " +
					"PRAGMA foreign_key_check (damaged data). Returns at most max_rows rows (default $DEFAULT_MAX_ROWS, at most " +
					"$MAX_ROWS), " +
					"with each column's declared_type in column_types (null for an expression; cut to at most 256 bytes, " +
					"as are column names). $VALUES_NOTE " +
					"TEXT cells are cut at $MAX_TEXT_BYTES bytes and BLOBs at $MAX_BLOB_BYTES: $CUT_CELLS_NOTE " +
					"A result also stops at about " +
					"${MAX_TOTAL_BYTES / (1024 * 1024)} MiB of cell bytes (has_more is then true), though the first row always " +
					"comes back whole. Use offset to page. " +
					"$PAGING_NOTE Writes are refused: use execute. A PRAGMA with an argument is refused unless it is " +
					"$READ_PRAGMAS_NOTE. $APP_FUNCTIONS_NOTE: read the rows or compute in plain SQL instead. $NON_WAL_NOTE",
				databaseSchema(
					"sql" to prop("string", "The SQL statement."),
					"args" to argsSchema(),
					"offset" to prop("integer", "Rows to skip. Default 0."),
					"max_rows" to prop("integer", "Rows to return. Default $DEFAULT_MAX_ROWS, at most $MAX_ROWS."),
					required = listOf("sql"),
				),
			) { call, args -> query(call, args) },
			tool(
				"execute",
				"Run a statement that writes",
				"Runs one SQL statement that writes, such as INSERT, UPDATE, DELETE, CREATE, DROP, ALTER or " +
					"PRAGMA user_version = n, on the app's database, in autocommit: it is committed at once and cannot be undone. " +
					"Returns changes, the rows the statement itself inserted, updated or deleted (not those of triggers or " +
					"foreign key actions), and 0 for one that changes no row, such as CREATE TABLE, and last_insert_rowid, " +
					"the rowid of the last row it inserted into a rowid table, or null when it inserted none (an UPDATE, " +
					"a WITHOUT ROWID table, an ignored row; rows inserted by triggers do not count). One statement per call; " +
					"BEGIN, COMMIT, ROLLBACK and SAVEPOINT are refused, so several statements cannot be made atomic. " +
					"A statement that does not write is refused: use query. Rows the statement returns (from RETURNING, or an " +
					"EXPLAIN of a write) come back as query returns them (columns, column_types, rows, storage_classes, " +
					"has_more, truncated_cells, truncated_cell_indexes), at " +
					"most max_rows (default $DEFAULT_MAX_ROWS, at most $MAX_ROWS) and about " +
					"${MAX_TOTAL_BYTES / (1024 * 1024)} MiB of cells; $CUT_CELLS_NOTE Every change is committed whatever is returned: " +
					"has_more true means the statement returned more rows than came back, and the omitted rows cannot be " +
					"recovered from this result or paged (that would write again); a follow-up query returns them only if the " +
					"data still exists, which it does not after a DELETE. With RETURNING, SQLite makes every change before the " +
					"first row comes back, so the time limit covers the whole write. A statement that fails returns no rows, " +
					"and SQLite rolls back " +
					"its changes, except that FAIL conflict resolution (OR FAIL, ON CONFLICT FAIL, RAISE(FAIL)) keeps the rows " +
					"changed before the failing one; the error then says how many were kept. Rows written by triggers or " +
					"foreign key actions may also be kept, even when the error counts none, so check the data before " +
					"retrying a failed write. $COMMIT_UNCERTAIN_NOTE " +
					"Foreign keys are enforced here whatever the app's own connections do: ON DELETE and ON UPDATE actions " +
					"run, and a write the app could make with foreign keys off may be refused. " +
					"Also refused: ATTACH, every PRAGMA that takes a value except user_version (no setting can be " +
					"changed), and PRAGMA locking_mode, busy_timeout, query_only, writable_schema, the heap limits and " +
					"temp_store_directory in any form, as they would reach the app's own connections. $WRITE_NOTE " +
					"The app is not told about the change: a screen showing this data may stay " +
					"stale until it reads it again. $ROOM_DESCRIPTION $APP_FUNCTIONS_NOTE.",
				databaseSchema(
					"sql" to prop("string", "The SQL statement."),
					"args" to argsSchema(),
					"max_rows" to
						prop("integer", "Rows to return, from RETURNING or EXPLAIN. Default $DEFAULT_MAX_ROWS, at most $MAX_ROWS."),
					"acknowledge_room" to
						prop(
							"boolean",
							"Set to true, after telling the user, to write to a Room database: Room's observers will not see the change.",
						),
					required = listOf("sql"),
				),
				readOnly = false,
			) { call, args -> execute(call, args) },
			tool(
				"explain_query_plan",
				"Explain a query plan",
				"Runs EXPLAIN QUERY PLAN on a SQL statement and returns SQLite's plan, or, with tree true, how SQLite parsed it. " +
					"The statement is not run. The plan is for read statements only; the tree is also for INSERT, UPDATE and DELETE. " +
					"A cell cut at $MAX_TEXT_BYTES bytes is listed as in query: $CUT_CELLS_NOTE $APP_FUNCTIONS_NOTE. $NON_WAL_NOTE",
				databaseSchema(
					"sql" to prop("string", "The SQL statement."),
					"args" to argsSchema(),
					"tree" to
						prop(
							"boolean",
							"Return tree, SQLite's parse tree as text, instead of plan. It shows how AND, OR and NOT group and what " +
								"each clause holds, before names are looked up. args is not used. Default false.",
						),
					required = listOf("sql"),
				),
			) { call, args -> explain(call, args) },
			tool(
				"get_stats",
				"Get statistics",
				"Returns page_count, page_size, freelist_count, and the row count of each table when the database has fewer than " +
					"$MAX_TABLES_FOR_COUNTS tables. Also what the sqlite3 shell's .dbinfo shows: schema_version, user_version, " +
					"application_id, encoding, auto_vacuum, journal_mode, schema_objects (counts by type) and schema_size (bytes " +
					"of CREATE statements), and header: the header fields no PRAGMA reads (write_format, read_format, " +
					"reserved_bytes, file_change_counter, schema_format, default_cache_size, autovacuum_top_root, " +
					"incremental_vacuum, software_version), when SQLite has sqlite_dbpage (else header_unavailable). " +
					"The .dbinfo fields are read last: when they fail (the call's time limit passing during the row counts, say), " +
					"those not read are left out and dbinfo_unavailable says why. $NON_WAL_NOTE",
				databaseSchema(),
			) { call, args -> getStats(call, args) },
			tool(
				"integrity_check",
				"Check integrity",
				"Runs PRAGMA quick_check, or the slower PRAGMA integrity_check when full is true. " +
					"ok is true when SQLite reports no problem. A message cut at $MAX_TEXT_BYTES bytes is listed as in query " +
					"(truncated_cells, truncated_cell_indexes: [message index, 0]). " +
					"Both checks fail with \"unknown function\" when a CHECK constraint or a " +
					"NOT NULL virtual generated column calls a function the app adds to its own connections. A full integrity_check " +
					"also fails on an index on such an expression and on a partial index whose WHERE calls one; " +
					"quick_check does not fail on those two, so use it then. " +
					"Views, triggers and other generated columns do not make either fail. $NON_WAL_NOTE " +
					"A full integrity_check of a big database that is not in WAL mode will stop early with that error.",
				databaseSchema("full" to prop("boolean", "Run the full integrity_check. Default false."), required = emptyList()),
			) { call, args -> integrityCheck(call, args) },
			tool(
				"suggest_indexes",
				"Suggest indexes",
				"Suggests indexes for one or more SQL statements, as the sqlite3 shell's .expert does (SQLite's ext/expert). " +
					"The statements are prepared, never run. By default (sample 0) no row of the app's data is read: the " +
					"suggestions rest on SQLite's default estimates, which assume large tables, so on a small table they can " +
					"name an index that would not help; check them with explain_query_plan. sample (1 to 100) first reads " +
					"every table that has an index, existing or suggested, and keeps that percentage of its rows for estimates " +
					"from the data: it costs a full scan of those tables in the app, and on a database that is not in WAL mode " +
					"it stops after 1.5 s (best effort: it can run up to about 3 s longer; use a lower sample, or 0). For each " +
					"statement, indexes lists the CREATE INDEX statements that would help " +
					"(empty when the existing ones suffice) and plan the query plan with them; candidates lists every index " +
					"weighed. Nothing is created. Only read statements can be analysed: an INSERT, UPDATE or DELETE fails with " +
					"\"not authorized\", because each statement is first prepared on the read-only connection. For an UPDATE or " +
					"DELETE send a SELECT with the same WHERE: SELECT * FROM t WHERE a = 1 for DELETE FROM t WHERE a = 1. " +
					"$APP_FUNCTIONS_NOTE.",
				databaseSchema(
					"sql" to prop("string", "One or more SQL statements."),
					"sample" to prop("integer", "Percentage of rows to read for the estimates, 0 to 100. Default 0: none."),
					required = listOf("sql"),
				),
			) { call, args -> suggestIndexes(call, args) },
			tool(
				"get_template_variables",
				"Get template variables",
				"Returns, in one call, what a SQL template (.read with a Pebble template, rendered by Code on the Go) can use " +
					"without reading the app's rows: app (package, version_name, version_code) and device (api_level, abi, abis, " +
					"locale), then for each database the app has open (or only database): path, name, library (the library " +
					"that owns it, such as androidx.work, recognised by file name; else null), user_version, journal_mode, " +
					"page_size, page_count; tables, each with type (table, virtual or shadow, the last for the tables a " +
					"virtual table such as FTS keeps its data in), without_rowid, column_count, columns (name, declared_type, " +
					"not_null, default as SQL text, primary_key: its position in the key from 1, else 0, generated), " +
					"primary_key (column names), indexes (name, unique, origin: c CREATE INDEX, u UNIQUE, pk PRIMARY KEY; " +
					"partial; columns, null for an expression) and foreign_keys (table, from, to: null names the parent's " +
					"primary key, on_update, on_delete) and error (null, or why this table's columns, indexes or foreign keys could not " +
					"be read, as for a virtual table whose module the server lacks; those lists are then empty); views (name) and " +
					"triggers (name, table); fts_tables (virtual tables using " +
					"fts3, fts4 or fts5); has_sqlite_sequence; and room, null unless the database has room_master_table: " +
					"schema_version (user_version), identity_hash, own_tables (room_master_table and room_table_modification_log, " +
					"when present) and fts_sync_triggers " +
					"(room_fts_content_sync_ triggers). sqlite_ tables are left out. A database that cannot be read is in " +
					"errors with the message, and so is each database left unread because the call's time limit passed " +
					"(\"not read: ...\"). truncated is true when a list stopped at $MAX_TEMPLATE_ROWS rows, or when a value " +
					"(a name, declared type or default) was longer than ${MAX_SCHEMA_SQL_BYTES / 1024} KiB and was cut. Row counts " +
					"and other reads of the data are not here: a template calls them as functions. The lists are read in separate " +
					"queries, so they are not one snapshot: if the app changes its schema during the call, a list can miss a row or " +
					"repeat one, or disagree with another list. $NON_WAL_NOTE",
				JSONObject()
					.put("type", "object")
					.put("additionalProperties", false)
					.put(
						"properties",
						JSONObject().put("database", prop("string", "Only this database, as list_databases gives it. Default: all.")),
					).put("required", JSONArray()),
			) { call, args -> getTemplateVariables(call, args) },
			tool(
				"lint_foreign_keys",
				"Check foreign key indexes",
				"Lists each foreign key and whether an index on the child table covers it, as the sqlite3 shell's " +
					".lint fkey-indexes does: without one, deleting or updating a parent row scans the child table. An " +
					"uncovered key has create_index, a statement that would cover it (not run). Unlike sqlite3, a child column " +
					"whose collation differs from its parent key's is not taken into account, and a WITHOUT ROWID child's " +
					"primary key counts when it starts with the key's columns. truncated is true past the first " +
					"$MAX_ROWS foreign key columns, and the last key, of which only some columns were read, is then left out. " +
					NON_WAL_NOTE,
				databaseSchema(),
			) { call, args -> lintForeignKeys(call, args) },
			tool(
				"dump",
				"Dump as SQL",
				"Returns a database, or one table with its indexes and triggers (for a virtual table, its shadow tables too), " +
					"as SQL text that rebuilds it, as the sqlite3 " +
					"shell's .dump does: PRAGMA foreign_keys=OFF, BEGIN TRANSACTION, each table's CREATE and INSERTs, then the " +
					"indexes, triggers and views, then COMMIT. A page holds at most $MAX_ROWS statements and about " +
					"${MAX_TOTAL_BYTES / (1024 * 1024)} MiB of characters (UTF-16 characters, not bytes: non-ASCII text takes up to 3 " +
					"bytes each), and a statement still goes in whole when the budget is nearly used, so a page can reach about " +
					"${2 * MAX_TOTAL_BYTES / (1024 * 1024)} MiB; pass next_cursor as cursor for the next, until complete is true. " +
					"A statement longer than ${DUMP_STATEMENT_BYTES / (1024 * 1024)} MiB is cut and listed in " +
					"truncated_statements (indexes into sql), and the dump is then not whole; so is an INSERT from a UTF-16 " +
					"database whose TEXT holds a NUL, which quote() cuts there, as the shell does. " +
					"Rows are read in rowid order, or a WITHOUT ROWID table's in its primary key's order, and a page starts after the " +
					"last row's key, so a late page costs no more than the first. next_cursor carries that key, so one too long " +
					"for a request (about ${DUMP_MAX_CURSOR_CHARS / 2 / 1024} KiB) stops the dump with an error. " +
					"A table with user columns named _rowid_, rowid " +
					"and oid is the exception: it is ordered by its _rowid_ column and paged by row count, so each page re-reads " +
					"the rows before it and, on a big table, can reach the time limit. Paging re-reads the schema, so a dump of a " +
					"database that changes between pages can miss or repeat rows. $NON_WAL_NOTE",
				databaseSchema(
					"table" to prop("string", "Only this table, with its indexes and triggers. Default: the whole database."),
					"cursor" to prop("string", "The next_cursor of the previous page. Default: the start."),
				),
			) { call, args -> dump(call, args) },
			tool(
				"export",
				"Export a query",
				"Runs one read-only SQL statement and returns its rows as CSV or SQL INSERT statements, as the sqlite3 shell's " +
					".mode csv and .mode insert do. CSV (RFC 4180, CRLF line ends): a header row on the first page unless " +
					"header is false, NULL as an empty field, the empty string as \"\", a BLOB as hex. insert: one " +
					"INSERT INTO table VALUES(...) per row, with literals that read back the same (X'..' for a BLOB). At most " +
					"max_rows rows (default $DEFAULT_MAX_ROWS, at most $MAX_ROWS) and about ${MAX_TOTAL_BYTES / (1024 * 1024)} " +
					"MiB of values per page; use offset to page ($PAGING_NOTE) A TEXT or BLOB value longer than " +
					"${EXPORT_VALUE_BYTES / 1024} KiB is cut, counted in truncated_cells, and the export is then not whole; " +
					"with more than ${MAX_TOTAL_BYTES / EXPORT_VALUE_BYTES} columns the limit is lower, $MAX_TOTAL_BYTES divided by the " +
					"column count but at least $MAX_TEXT_BYTES bytes, so that one row stays within about " +
					"${MAX_TOTAL_BYTES / (1024 * 1024)} MiB (2000 columns: $MAX_TEXT_BYTES bytes each, about 7.8 MiB). " +
					"$APP_FUNCTIONS_NOTE. $NON_WAL_NOTE",
				databaseSchema(
					"sql" to prop("string", "The SQL statement."),
					"args" to argsSchema(),
					"format" to
						JSONObject()
							.put("type", "string")
							.put("enum", JSONArray(listOf("csv", "insert")))
							.put("description", "csv or insert."),
					"table" to prop("string", "insert: the table name in the statements. Default \"table\"."),
					"header" to prop("boolean", "csv: a header row on the first page (offset 0). Default true."),
					"offset" to prop("integer", "Rows to skip. Default 0."),
					"max_rows" to prop("integer", "Rows to return. Default $DEFAULT_MAX_ROWS, at most $MAX_ROWS."),
					required = listOf("sql", "format"),
				),
			) { call, args -> export(call, args) },
			tool(
				"get_events",
				"Get SQL events",
				"Returns the SQL the app ran and what it cost (counters), oldest first. Pass the returned next as after and " +
					"the returned run as run to continue; dropped counts events that left the buffer unread. reset true means " +
					"the app restarted " +
					"(run differs, or after is past the newest event), and events are read from the start. " +
					"The first call starts recording bound values into the SQL; " +
					"that stops ${EVENTS_IDLE_MS / 1000} s after the last get_events call, so call it at least that often while " +
					"watching. " +
					"kind is statement (one starts; a trigger's SQL starts with --), profile (one finished: duration_nanos; rows, the " +
					"rows it returned; changes, the rows it changed itself, not through triggers, null for a read; null when the " +
					"statement's start was not seen; and counters, null then too), close, or row. counters says what the run cost, its " +
					"triggers included: full_scan_steps, steps through tables or indexes with no index to narrow the search " +
					"(count(*) with no WHERE is not counted); sorts, sorts no index could spare; auto_index_rows, rows put in an " +
					"index SQLite built for that run only, because a join had none; vm_steps, the instructions SQLite ran. High " +
					"counts for few rows suggest a missing index: check with explain_query_plan or EXPLAIN QUERY PLAN. " +
					"execution_id names one run of a statement: a statement event's " +
					"own seq, and on that run's profile and row events the same number, so rows of statements stepped in turn " +
					"are told apart by it. It is null for close, a trigger's statements, a statement an app function runs inside a " +
					"callback (its SQL also starts with --), an EXPLAIN's profile, and a statement whose start was not seen; a " +
					"statement pushed out after more than 16 were stepped in turn keeps its id on its statement event, but its " +
					"later profile and row events have null. A run can have more than one profile (a retry after a schema " +
					"change, or a profile with rows 0 from a step that met a busy lock, before the run's rows), or none at its " +
					"end. " +
					"With include_rows true (the default), the app's statements " +
					"after the call also record their first $EVENT_ROWS_PER_STATEMENT rows as row events: row_number (from 1), " +
					"column_count, values, storage_classes, cut_values (indexes of values cut, by the $EVENT_VALUE_BYTES-byte " +
					"limit or by the room left in the row's ${EVENT_ROW_BYTES / 1024} KiB: a TEXT keeps the first bytes that " +
					"fit, at most $EVENT_VALUE_BYTES bytes, and none past 1 MiB; a BLOB keeps none, so its hex is empty and its " +
					"bytes 0) and cut_sizes (each cut value's whole size in bytes, in the order of cut_values); a row's data " +
					"stops at ${EVENT_ROW_BYTES / 1024} KiB, so the value that reaches it can be cut and the columns after it " +
					"left out (values then holds fewer than column_count); truncated is true either way. A profile's rows_cut " +
					"says rows went unrecorded past the limit. " +
					"$VALUES_NOTE Recording rows costs the app a few microseconds a row, so pass include_rows false when you need " +
					"only the SQL; it then stops, and row events are left out. Recording is one switch shared by every client: the " +
					"latest get_events call, from any client, sets it for all of them.",
				JSONObject()
					.put("type", "object")
					.put("additionalProperties", false)
					.put(
						"properties",
						JSONObject()
							.put("after", prop("integer", "Cursor: the next from the last call. Default 0."))
							.put(
								"run",
								prop("string", "The run from the last call. If it differs from the current, the read starts from 0."),
							).put("include_rows", prop("boolean", "Record and return rows the app's statements return. Default true.")),
					).put("required", JSONArray()),
			) { _, args -> getEvents(args) },
		)

	private fun tool(
		name: String,
		title: String,
		description: String,
		inputSchema: JSONObject = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
		readOnly: Boolean = true,
		run: (Call, JSONObject) -> JSONObject,
	) = McpTool(name, title, description, inputSchema, readOnly = readOnly, destructive = !readOnly, run = { args, deadline, cancel ->
		val call = Call(deadline, cancel)
		val start = clock()
		synchronized(stateLock) { expireIdleClientLocked() }
		var outcome = "error"
		try {
			run(call, args).also { outcome = "ok" }
		} catch (e: McpToolError) {
			outcome =
				when {
					e.details?.optBoolean("cancelled") == true -> "cancelled"
					e.details?.optBoolean("server_stopping") == true -> "server stopping"
					e.details?.optInt("sqlite_code") == DebugEngineException.SQLITE_INTERRUPT -> "time limit"
					else -> "error"
				}
			throw e
		} finally {
			val total = clock() - start
			log("$name: waited ${call.waitedMs} ms for the lock, ran ${total - call.waitedMs} ms, $outcome")
		}
	})

	private fun prop(
		type: String,
		description: String,
	) = JSONObject().put("type", type).put("description", description)

	private fun argsSchema() =
		JSONObject()
			.put("type", JSONArray(listOf("array", "object")))
			// Typing the values lets a model fill an object by name: Gemini sends {} for one whose keys are untyped.
			.put("additionalProperties", JSONObject().put("type", JSONArray(listOf("string", "number", "null"))))
			.put(
				"description",
				"Values to bind: null, numbers or strings. An array binds by position (? and ?NNN, by number); an object binds " +
					"by name (:name, @name, \$name, ?NNN), with keys written as in the SQL. A key without a prefix, such as id, " +
					"matches :id, @id and \$id; a ?NNN key keeps its ?. Every parameter needs a value, and every key a parameter.",
			)

	private fun databaseSchema(
		vararg extra: Pair<String, JSONObject>,
		required: List<String> = emptyList(),
	): JSONObject {
		val props = JSONObject().put("database", prop("string", "The database path, as list_databases gives it."))
		extra.forEach { props.put(it.first, it.second) }
		return JSONObject()
			.put("type", "object")
			.put("properties", props)
			.put("additionalProperties", false)
			.put("required", JSONArray(listOf("database") + required))
	}

	private fun canonical(path: String): String = runCatching { File(path).canonicalPath }.getOrDefault(path)

	private fun listDatabases(): JSONObject {
		val connections = engine.connections()
		val byPath = LinkedHashMap<String, MutableList<AppConnection>>()
		for (c in connections) if (c.path.isNotEmpty()) byPath.getOrPut(c.path) { mutableListOf() } += c
		// The folder may be reached through a link (/data/user/0/<pkg> and /data/data/<pkg>), so match resolved paths.
		val openCanonical = byPath.keys.map { canonical(it) }.toSet()
		val list = JSONArray()
		for ((path, conns) in byPath) {
			// Same rule as runChecked: a path whose app connections are all closing is not available.
			list.put(JSONObject().put("path", path).put("available", conns.any { !it.closing }).put("connections", conns.size))
		}
		databaseDir?.listFiles()?.sortedBy { it.name }?.forEach { f ->
			if (!f.isFile || SIDE_FILE_SUFFIXES.any { f.name.endsWith(it) }) return@forEach
			if (canonical(f.absolutePath) in openCanonical) return@forEach
			list.put(JSONObject().put("path", f.absolutePath).put("available", false).put("connections", 0))
		}
		return JSONObject().put("databases", list)
	}

	private fun listConnections(): JSONObject {
		val list = JSONArray()
		for (c in engine.connections()) {
			list.put(
				JSONObject()
					.put("id", encodeLong(c.id))
					.put("path", c.path)
					.put("read_only", c.readOnly)
					.put("closing", c.closing)
					.put("opened_at_epoch_nanos", encodeLong(c.openedAtEpochNanos))
					.put("open_thread_id", encodeLong(c.openThreadId)),
			)
		}
		return JSONObject().put("connections", list)
	}

	private fun getSchema(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val result =
			run(
				call,
				args,
				"SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name",
				Bind.NONE,
				0,
				QueryLimits(MAX_ROWS, MAX_SCHEMA_SQL_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES),
			)
		val groups = linkedMapOf("table" to JSONArray(), "index" to JSONArray(), "view" to JSONArray(), "trigger" to JSONArray())
		result.rows.forEachIndexed { r, row ->
			val item =
				JSONObject()
					.put("name", encodeValue(row[1]))
					.put("table", encodeValue(row[2]))
					.put("sql", encodeValue(row[3]))
					.put("truncated", row.indices.any { result.isTruncated(r, it) })
			groups[row[0] as? String]?.put(item)
		}
		return JSONObject()
			.put("tables", groups["table"])
			.put("indexes", groups["index"])
			.put("views", groups["view"])
			.put("triggers", groups["trigger"])
			.put("truncated", result.hasMore || result.truncatedCells > 0)
			.put("truncated_cells", result.truncatedCells)
	}

	private fun query(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val sql = stringArg(args, "sql")
		val offset = intArg(args, "offset", 0, 0, Long.MAX_VALUE)
		val maxRows = intArg(args, "max_rows", DEFAULT_MAX_ROWS.toLong(), 1, MAX_ROWS.toLong()).toInt()
		val result = run(call, args, sql, bindArgs(args), offset, QueryLimits(maxRows, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES))
		val out = encodeResult(result, offset)
		out.put("note", PAGING_NOTE)
		return out
	}

	private fun execute(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val sql = stringArg(args, "sql")
		val bind = bindArgs(args)
		val maxRows = intArg(args, "max_rows", DEFAULT_MAX_ROWS.toLong(), 1, MAX_ROWS.toLong()).toInt()
		val acknowledge =
			when (val v = args.opt("acknowledge_room")) {
				null, JSONObject.NULL -> false
				is Boolean -> v
				else -> throw McpToolError("acknowledge_room must be true or false.")
			}
		val path = checkedPath(call, args)
		if (!call.locked { path in roomAcknowledged } && isRoomDatabase(call, path)) {
			if (!acknowledge) {
				throw McpToolError(ROOM_WARNING, JSONObject().put("room", true).put("acknowledge_with", "acknowledge_room"))
			}
			call.locked { roomAcknowledged += path }
		}
		val limits = QueryLimits(maxRows, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)
		val result = withConnection(call, path, writable = true) { it.execute(sql, bind.values, bind.names, limits, call.deadline) }
		// Rows only for a statement with result columns (RETURNING, EXPLAIN); there is no offset to page with.
		val out =
			if (result.rows.columns.isEmpty()) {
				JSONObject()
			} else {
				encodeResult(result.rows, 0).also {
					it.remove("offset")
					it.remove("next_offset")
				}
			}
		return out
			.put("changes", encodeLong(result.changes))
			.put("last_insert_rowid", result.lastInsertRowid?.let { encodeLong(it) } ?: JSONObject.NULL)
	}

	/** Room creates room_master_table in every database it opens; read on the read-only connection. */
	private fun isRoomDatabase(
		call: Call,
		path: String,
	): Boolean =
		runChecked(
			call,
			path,
			"SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'room_master_table'",
			Bind.NONE,
			0,
			QueryLimits(1, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES),
		).rows.isNotEmpty()

	private fun explain(
		call: Call,
		args: JSONObject,
	): JSONObject {
		if (booleanArg(args, "tree")) return parseTree(call, args)
		val result =
			run(
				call,
				args,
				"EXPLAIN QUERY PLAN " + stringArg(args, "sql"),
				bindArgs(args),
				0,
				QueryLimits(MAX_ROWS, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES),
			)
		return JSONObject()
			.put("plan", rowsAsObjects(result))
			.put("truncated_cells", result.truncatedCells)
			.put("truncated_cell_indexes", truncatedCellIndexes(result))
	}

	private fun parseTree(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val sql = stringArg(args, "sql")
		val path = checkedPath(call, args)
		val tree =
			withConnection(call, path, writable = false) { it.parseTree(sql, MAX_TREE_BYTES) }
				?: throw McpToolError("SQLite has a parse tree only for SELECT, INSERT, UPDATE, DELETE and CREATE TABLE ... AS.")
		return JSONObject().put("tree", tree)
	}

	private fun getStats(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val limits = QueryLimits(MAX_ROWS, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)
		val path = checkedPath(call, args)

		fun pragma(name: String) = runChecked(call, path, "PRAGMA $name", Bind.NONE, 0, limits).rows.firstOrNull()?.firstOrNull()
		val pageCount = pragma("page_count") as? Long
		val pageSize = pragma("page_size") as? Long
		val out =
			JSONObject()
				.put("page_count", encodeValue(pageCount))
				.put("page_size", encodeValue(pageSize))
				.put("freelist_count", encodeValue(pragma("freelist_count")))
		if (pageCount != null && pageSize != null) out.put("size_bytes", encodeLong(pageCount * pageSize))
		val tables =
			runChecked(
				call,
				path,
				"SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name",
				Bind.NONE,
				0,
				limits,
			).rows
				.map { it[0] as String }
		if (tables.size < MAX_TABLES_FOR_COUNTS) {
			val counts = JSONObject()
			for (t in tables) {
				val n =
					try {
						runChecked(
							call,
							path,
							"SELECT COUNT(*) FROM ${quoteIdentifier(t)}",
							Bind.NONE,
							0,
							limits,
						).rows.firstOrNull()?.firstOrNull()
					} catch (e: McpToolError) {
						// One table's failure is its count's text; a cancel or a server stop ends the call.
						if (endsCall(e)) throw e
						e.message
					}
				counts.put(t, encodeValue(n))
			}
			out.put("row_counts", counts)
		} else {
			// The list above stops at MAX_ROWS, so a full one is a lower bound.
			val count = if (tables.size >= MAX_ROWS) "at least ${tables.size}" else "${tables.size}"
			out.put("row_counts_skipped", "The database has $count tables; counts are given only under $MAX_TABLES_FOR_COUNTS.")
		}
		addDbinfo(call, path, out, limits)
		return out
	}

	/**
	 * What sqlite3's .dbinfo adds: PRAGMA values, schema object counts and size, and the header fields no PRAGMA
	 * reads, from page 1 through sqlite_dbpage when SQLite was built with it. Never from the file itself: closing
	 * any descriptor to it would drop the app's POSIX locks on it. It runs after the row counts, which can use up the
	 * call's time limit: a failure here (the time limit, a lock) leaves out the fields not read yet, with the reason in
	 * dbinfo_unavailable, and keeps what get_stats has already gathered.
	 */
	private fun addDbinfo(
		call: Call,
		path: String,
		out: JSONObject,
		limits: QueryLimits,
	) {
		fun pragma(name: String) = runChecked(call, path, "PRAGMA $name", Bind.NONE, 0, limits).rows.firstOrNull()?.firstOrNull()
		try {
			for (name in listOf("schema_version", "user_version", "application_id", "encoding", "auto_vacuum", "journal_mode")) {
				out.put(name, encodeValue(pragma(name)))
			}
			val objects =
				JSONObject()
					.put("table", 0)
					.put("index", 0)
					.put("trigger", 0)
					.put("view", 0)
			var schemaSize = 0L
			for (
			row in runChecked(
				call,
				path,
				// bytes, not characters: length() of TEXT counts characters, of a BLOB bytes
				"SELECT type, count(*), total(length(CAST(sql AS BLOB))) FROM sqlite_master GROUP BY type",
				Bind.NONE,
				0,
				limits,
			).rows
			) {
				objects.put(row[0] as String, row[1] as Long)
				schemaSize += (row[2] as Double).toLong()
			}
			out.put("schema_objects", objects).put("schema_size", schemaSize)
		} catch (e: McpToolError) {
			if (endsCall(e)) throw e
			out.put(
				"dbinfo_unavailable",
				"Some .dbinfo fields could not be read (${e.message}), so they and the header fields are left out.",
			)
			return
		}
		val page =
			try {
				runChecked(call, path, "SELECT data FROM sqlite_dbpage WHERE pgno = 1", Bind.NONE, 0, limits)
					.rows
					.firstOrNull()
					?.firstOrNull()
			} catch (e: McpToolError) {
				if (endsCall(e)) throw e
				// not only a missing sqlite_dbpage: the time limit or a lock fails the read too
				out.put("header_unavailable", "Page 1 could not be read (${e.message}), so the header fields are left out.")
				return
			}
		val fields = (page as? ByteArray)?.let { ShellFormat.headerFields(it) }
		if (fields == null) {
			out.put("header_unavailable", "Page 1 could not be read.")
			return
		}
		out.put("header", JSONObject().also { h -> fields.forEach { (k, v) -> h.put(k, v) } })
	}

	private fun booleanArg(
		args: JSONObject,
		name: String,
	): Boolean =
		when (val v = args.opt(name)) {
			null, JSONObject.NULL -> false
			is Boolean -> v
			else -> throw McpToolError("$name must be true or false.")
		}

	private fun integrityCheck(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val full = booleanArg(args, "full")
		val pragma = if (full) "PRAGMA integrity_check" else "PRAGMA quick_check"
		val result = run(call, args, pragma, Bind.NONE, 0, QueryLimits(MAX_ROWS, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES))
		val messages = result.rows.map { it.firstOrNull()?.toString() ?: "" }
		return JSONObject()
			.put("check", if (full) "integrity_check" else "quick_check")
			.put("ok", messages == listOf("ok"))
			.put("messages", JSONArray(messages))
			.put("truncated_cells", result.truncatedCells)
			.put("truncated_cell_indexes", truncatedCellIndexes(result))
	}

	private fun suggestIndexes(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val sql = stringArg(args, "sql")
		val sample = intArg(args, "sample", 0, 0, 100).toInt()
		val path = checkedPath(call, args)
		val result = withConnection(call, path, writable = false) { it.suggestIndexes(sql, sample, call.deadline) }

		fun lines(text: String?) = JSONArray(text?.lines()?.map { it.trimEnd() }?.filter { it.isNotEmpty() } ?: emptyList<String>())
		val statements = JSONArray()
		for (st in result.statements) {
			statements.put(JSONObject().put("sql", st.sql).put("indexes", lines(st.indexes)).put("plan", lines(st.plan)))
		}
		return JSONObject().put("statements", statements).put("candidates", lines(result.candidates))
	}

	private class ForeignKey(
		val child: String,
		val parent: String,
	) {
		val from = mutableListOf<String>()
		val to = mutableListOf<String?>()
	}

	private fun lintForeignKeys(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val path = checkedPath(call, args)
		val limits = QueryLimits(MAX_ROWS, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)
		val list =
			runChecked(
				call,
				path,
				"SELECT s.name, f.id, f.\"table\", f.\"from\", f.\"to\" FROM sqlite_master AS s, " +
					"pragma_foreign_key_list(s.name) AS f WHERE s.type = 'table' ORDER BY s.name, f.id, f.seq",
				Bind.NONE,
				0,
				limits,
			)
		// A cut list ends inside a foreign key with some of its columns missing: checking that key would test a
		// partial one and could call it covered. Drop its rows (the list is ordered by table, id, seq).
		var rows = list.rows
		if (list.hasMore && rows.isNotEmpty()) {
			val last = rows.last()
			rows = rows.dropLastWhile { it[0] == last[0] && it[1] == last[1] }
		}
		// a cut table or column name would be checked, or suggested in CREATE INDEX, as another identifier
		for (r in rows.indices) {
			if (listOf(0, 2, 3, 4).any { list.isTruncated(r, it) }) {
				throw McpToolError(
					"Table \"${rows[r][0]}\" has a foreign key that names a table or column longer than ${limits.maxTextBytes} " +
						"bytes, which lint_foreign_keys cannot check.",
				)
			}
		}
		val keys = LinkedHashMap<Pair<String, Any?>, ForeignKey>()
		for (row in rows) {
			val key = keys.getOrPut((row[0] as String) to row[1]) { ForeignKey(row[0] as String, row[2] as String) }
			key.from += row[3] as String
			key.to += row[4] as String?
		}
		val out = JSONArray()
		var uncovered = 0
		val suggested = mutableSetOf<String>()
		for (key in keys.values) {
			// A key naming no parent columns refers to the parent's primary key, as in the shell's LEFT JOIN on pragma_table_info.
			val parentColumns =
				if (key.to.all { it != null }) {
					key.to.map { it!! }
				} else {
					val pk =
						runChecked(
							call,
							path,
							"SELECT name FROM pragma_table_info(?) WHERE pk > 0 ORDER BY pk",
							Bind(listOf(key.parent), null),
							0,
							limits,
						)
					if (pk.rows.indices.any { pk.isTruncated(it, 0) }) {
						throw McpToolError(
							"Table \"${key.parent}\" has a primary key column name longer than ${limits.maxTextBytes} bytes, " +
								"which lint_foreign_keys cannot report.",
						)
					}
					pk.rows.map { it[0] as String }
				}
			val child = quoteIdentifier(key.child)
			val plan =
				runChecked(
					call,
					path,
					"EXPLAIN QUERY PLAN SELECT 1 FROM $child WHERE " + key.from.joinToString(" AND ") { "$child.${quoteIdentifier(it)}=?" },
					Bind(List(key.from.size) { null }, null),
					0,
					limits,
				).rows.firstOrNull()?.getOrNull(3) as? String ?: ""
			// The shell's two patterns (lintFkeyIndexes in shell.c.in), and a third the shell lacks: a WITHOUT ROWID
			// table's primary key, whose b-tree holds every column, so a search on it covers the key.
			val terms = "(" + key.from.joinToString(" AND ") { "*=?" } + ")"
			val covered =
				ShellFormat.globMatches("SEARCH ${key.child} USING COVERING INDEX*$terms", plan) ||
					ShellFormat.globMatches("SEARCH ${key.child} USING PRIMARY KEY $terms", plan) ||
					ShellFormat.globMatches("SEARCH * USING INTEGER PRIMARY KEY (rowid=?)", plan)
			val item =
				JSONObject()
					.put("child_table", key.child)
					.put("child_columns", JSONArray(key.from))
					.put("parent_table", key.parent)
					.put("parent_columns", JSONArray(parentColumns))
					.put("covered", covered)
			if (!covered) {
				uncovered++
				val name = freeIndexName(call, path, key.child + "_" + key.from.joinToString("_"), suggested, limits)
				item.put(
					"create_index",
					"CREATE INDEX ${quoteIdentifier(name)} ON $child(" + key.from.joinToString(", ") { quoteIdentifier(it) } + ");",
				)
			}
			out.put(item)
		}
		return JSONObject().put("foreign_keys", out).put("uncovered", uncovered).put("truncated", list.hasMore)
	}

	private fun getTemplateVariables(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val paths =
			if (args.opt("database") == null || args.opt("database") == JSONObject.NULL) {
				knownPaths(engine.connections()).sorted()
			} else {
				listOf(checkedPath(call, args))
			}
		val out = JSONObject()
		val env = environment()
		out.put("app", env?.optJSONObject("app") ?: JSONObject.NULL)
		out.put("device", env?.optJSONObject("device") ?: JSONObject.NULL)
		val databases = JSONArray()
		val errors = JSONArray()
		var truncated = false
		for ((i, path) in paths.withIndex()) {
			try {
				val db = TemplateReader(call, path)
				databases.put(db.read())
				truncated = truncated || db.truncated
			} catch (e: McpToolError) {
				if (endsCall(e)) throw e
				errors.put(JSONObject().put("database", path).put("error", e.message))
				if (clock() >= call.deadline) {
					// Past the time limit every later database fails the same way: stop, as the call is over, but say which were left.
					for (skipped in paths.drop(i + 1)) errors.put(JSONObject().put("database", skipped).put("error", TIME_LIMIT_SKIP))
					break
				}
			} catch (e: InterruptedException) {
				throw e
			} catch (e: Exception) {
				// One database's odd answer (a value of another type, say) must not lose the others. An Error still propagates.
				errors.put(JSONObject().put("database", path).put("error", "${e.javaClass.simpleName}: ${e.message}"))
			}
		}
		return out
			.put("databases", databases)
			.put("errors", errors)
			.put("truncated", truncated)
	}

	/** get_template_variables for one database. */
	private inner class TemplateReader(
		val call: Call,
		val path: String,
	) {
		var truncated = false

		// Names, declared types, defaults and CREATE VIRTUAL TABLE statements as long as get_schema reads a statement:
		// query's 4 KiB would cut a long DEFAULT literal, which a template splices into SQL.
		private val limits = QueryLimits(MAX_ROWS, MAX_SCHEMA_SQL_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)

		/**
		 * Every row of [sql], page by page, up to [MAX_TEMPLATE_ROWS]. A value cut at the text limit sets [truncated] unless
		 * [cutIsWhole] says the cut part is all this reads of it (row, column).
		 */
		private fun rows(
			sql: String,
			cutIsWhole: (List<Any?>, Int) -> Boolean = { _, _ -> false },
		): List<List<Any?>> {
			val all = ArrayList<List<Any?>>()
			while (true) {
				val page = runChecked(call, path, sql, Bind.NONE, all.size.toLong(), limits)
				for (cell in page.truncatedCellIndexes) {
					val row = (cell / page.columns.size).toInt()
					if (!cutIsWhole(page.rows[row], (cell % page.columns.size).toInt())) truncated = true
				}
				all.addAll(page.rows)
				// Pages need not end on the cap (a page stops early at the byte budget), so the last one can cross it too.
				if (all.size > MAX_TEMPLATE_ROWS || (all.size == MAX_TEMPLATE_ROWS && page.hasMore)) {
					truncated = true
					return all.subList(0, MAX_TEMPLATE_ROWS)
				}
				if (!page.hasMore) return all
				if (page.rows.isEmpty()) {
					// More was promised but none came: the list may be short.
					truncated = true
					return all
				}
			}
		}

		/**
		 * Reads one list that joins `pragma_table_list` to a per-table pragma, handing each row to [onRow]. [sql] takes an
		 * extra condition on `t.name` (empty for every table). A table the pragma cannot read (a virtual table whose module
		 * this connection lacks fails with "no such module") would fail the whole join and blank the database, so when the
		 * join fails each table is read alone and only the one that fails loses this list, with the message in its `error`.
		 * Nothing from a failed attempt is handed over: [rows] returns only a whole list.
		 */
		private fun readPerTable(
			tables: Map<String, TemplateTable>,
			sql: (String) -> String,
			onRow: (List<Any?>) -> Unit,
		) {
			try {
				rows(sql("")).forEach(onRow)
			} catch (e: McpToolError) {
				// Past the time limit, or for a failure no single table caused (a dropped connection, an unknown database,
				// corruption), the database is in errors as before: reading each table would only repeat the failure.
				if (clock() >= call.deadline || !isPerTableFailure(e)) throw e
				var failed = 0
				var first: McpToolError? = null
				// The row cap is for the list, not for each table: what the tables read so far counts.
				var total = 0
				for (table in tables.values) {
					val remaining = MAX_TEMPLATE_ROWS - total
					if (remaining <= 0) {
						truncated = true
						break
					}
					try {
						val got = rows(sql(" AND t.name = '${table.name.replace("'", "''")}'"))
						val use =
							if (got.size > remaining) {
								truncated = true
								got.subList(0, remaining)
							} else {
								got
							}
						use.forEach(onRow)
						total += use.size
					} catch (inner: McpToolError) {
						// A lock, corruption or the time limit is the database's failure, as for the all-tables query.
						if (clock() >= call.deadline || !isPerTableFailure(inner)) throw inner
						failed++
						if (first == null) first = inner
						if (table.error == null) table.error = inner.message ?: "could not be read"
					}
				}
				// Every table failing is a failure of the database, not of some tables.
				if (failed > 0 && failed == tables.size) throw first!!
			}
		}

		/**
		 * True for what one table's pragma can raise alone: SQLite's generic error (code 1) for a virtual table whose module
		 * this connection lacks ("no such module: fts4") or whose constructor fails ("vtable constructor failed").
		 */
		private fun isPerTableFailure(e: McpToolError): Boolean =
			e.details?.optInt("sqlite_code") == 1 &&
				Regex("no such module|vtable constructor|virtual table", RegexOption.IGNORE_CASE).containsMatchIn(e.message ?: "")

		private fun pragma(name: String) = runChecked(call, path, "PRAGMA $name", Bind.NONE, 0, limits).rows.firstOrNull()?.firstOrNull()

		fun read(): JSONObject {
			val userVersion = pragma("user_version")
			val db =
				JSONObject()
					.put("path", path)
					.put("name", File(path).name)
					.put("library", LIBRARY_DATABASES[File(path).name] ?: JSONObject.NULL)
					.put("user_version", encodeValue(userVersion))
					.put("journal_mode", encodeValue(pragma("journal_mode")))
					.put("page_size", encodeValue(pragma("page_size")))
					.put("page_count", encodeValue(pragma("page_count")))

			val tables = LinkedHashMap<String, TemplateTable>()
			var hasSqliteSequence = false
			for (row in rows("SELECT name, type, wr FROM pragma_table_list WHERE schema = 'main' AND type <> 'view' ORDER BY name")) {
				val name = row[0] as String
				if (name == "sqlite_sequence") hasSqliteSequence = true
				if (isInternal(name)) continue
				tables[name] = TemplateTable(name, row[1] as String, row[2] == 1L)
			}
			readPerTable(
				tables,
				{ only ->
					"SELECT t.name, c.name, c.type, c.\"notnull\", c.dflt_value, c.pk, c.hidden FROM pragma_table_list AS t, " +
						"pragma_table_xinfo(t.name, t.schema) AS c WHERE t.schema = 'main' AND t.type <> 'view'$only ORDER BY t.name, c.cid"
				},
			) { row ->
				val table = tables[row[0] as String] ?: return@readPerTable
				// hidden 1 is a virtual table's hidden column (such as FTS's own); 2 and 3 are generated columns.
				val hidden = row[6] as Long
				if (hidden == 1L) return@readPerTable
				table.columns +=
					JSONObject()
						.put("name", row[1])
						.put("declared_type", row[2])
						.put("not_null", row[3] == 1L)
						.put("default", row[4] ?: JSONObject.NULL)
						.put("primary_key", row[5])
						.put("generated", hidden >= 2L)
				val pk = row[5] as Long
				if (pk > 0) table.primaryKey += (pk to row[1] as String)
			}
			readPerTable(
				tables,
				{ only ->
					"SELECT t.name, il.name, il.\"unique\", il.origin, il.partial, ii.name FROM pragma_table_list AS t, " +
						"pragma_index_list(t.name, t.schema) AS il, pragma_index_xinfo(il.name, t.schema) AS ii " +
						"WHERE t.schema = 'main' AND t.type IN ('table', 'shadow') AND ii.key = 1$only ORDER BY t.name, il.name, ii.seqno"
				},
			) { row ->
				val table = tables[row[0] as String] ?: return@readPerTable
				val name = row[1] as String
				val index =
					table.indexes.getOrPut(name) {
						JSONObject()
							.put("name", name)
							.put("unique", row[2] == 1L)
							.put("origin", row[3])
							.put("partial", row[4] == 1L)
							.put("columns", JSONArray())
					}
				index.getJSONArray("columns").put(row[5] ?: JSONObject.NULL)
			}
			readPerTable(
				tables,
				{ only ->
					"SELECT t.name, f.id, f.\"table\", f.\"from\", f.\"to\", f.on_update, f.on_delete FROM pragma_table_list AS t, " +
						"pragma_foreign_key_list(t.name, t.schema) AS f WHERE t.schema = 'main' AND t.type = 'table'$only " +
						"ORDER BY t.name, f.id, f.seq"
				},
			) { row ->
				val table = tables[row[0] as String] ?: return@readPerTable
				val key =
					table.foreignKeys.getOrPut(row[1] as Long) {
						JSONObject()
							.put("table", row[2])
							.put("from", JSONArray())
							.put("to", JSONArray())
							.put("on_update", row[5])
							.put("on_delete", row[6])
					}
				key.getJSONArray("from").put(row[3])
				key.getJSONArray("to").put(row[4] ?: JSONObject.NULL)
			}

			val views = JSONArray()
			val triggers = JSONArray()
			val ftsTables = JSONArray()
			val ftsSyncTriggers = JSONArray()
			// A virtual table's module is the word after USING: only that is read of the statement, so a statement cut past it
			// gives the whole answer.
			for (row in rows(
				"SELECT type, name, tbl_name, CASE WHEN type = 'table' THEN sql END FROM sqlite_master " +
					"WHERE type IN ('view', 'trigger') OR (type = 'table' AND sql LIKE 'CREATE VIRTUAL TABLE%') ORDER BY type, name",
			) { row, column -> column == 3 && virtualModule(row[3] as String?) != null }) {
				val name = row[1] as String
				when (row[0]) {
					"view" -> {
						views.put(JSONObject().put("name", name))
					}

					"trigger" -> {
						triggers.put(JSONObject().put("name", name).put("table", row[2]))
						if (name.startsWith(ROOM_FTS_SYNC_PREFIX)) ftsSyncTriggers.put(name)
					}

					"table" -> {
						if (virtualModule(row[3] as String?)?.lowercase() in FTS_MODULES) ftsTables.put(name)
					}
				}
			}

			db.put("tables", JSONArray(tables.values.map { it.toJson() }))
			db.put("views", views)
			db.put("triggers", triggers)
			db.put("fts_tables", ftsTables)
			db.put("has_sqlite_sequence", hasSqliteSequence)
			db.put(
				"room",
				if (isRoomMasterTable(tables["room_master_table"])) {
					// Room writes its one row with id 42 (RoomMasterTable.DEFAULT_ID).
					val hash =
						runChecked(call, path, "SELECT identity_hash FROM room_master_table WHERE id = 42", Bind.NONE, 0, limits)
							.rows
							.firstOrNull()
							?.firstOrNull()
					JSONObject()
						.put("schema_version", encodeValue(userVersion))
						.put("identity_hash", hash ?: JSONObject.NULL)
						.put("own_tables", JSONArray(tables.keys.filter { it in ROOM_OWN_TABLES }))
						.put("fts_sync_triggers", ftsSyncTriggers)
				} else {
					JSONObject.NULL
				},
			)
			return db
		}

		private fun isInternal(name: String) = name.regionMatches(0, "sqlite_", 0, 7, ignoreCase = true)

		/**
		 * Room's table, by its shape too: an app's own `room_master_table` without the `id` and `identity_hash` columns
		 * would fail the identity read and with it the whole database, so it is left as an ordinary table.
		 */
		private fun isRoomMasterTable(table: TemplateTable?): Boolean {
			val columns = table?.columns?.map { it.optString("name") } ?: return false
			return "id" in columns && "identity_hash" in columns
		}
	}

	private class TemplateTable(
		val name: String,
		val type: String,
		val withoutRowid: Boolean,
	) {
		val columns = mutableListOf<JSONObject>()
		val primaryKey = mutableListOf<Pair<Long, String>>()
		val indexes = LinkedHashMap<String, JSONObject>()
		val foreignKeys = LinkedHashMap<Long, JSONObject>()

		/** Why a list of this table could not be read (a virtual table whose module is missing, say), else null. */
		var error: String? = null

		fun toJson(): JSONObject =
			JSONObject()
				.put("name", name)
				.put("type", type)
				.put("without_rowid", withoutRowid)
				.put("column_count", columns.size)
				.put("columns", JSONArray(columns))
				.put("primary_key", JSONArray(primaryKey.sortedBy { it.first }.map { it.second }))
				.put("indexes", JSONArray(indexes.values))
				.put("foreign_keys", JSONArray(foreignKeys.values))
				.put("error", error ?: JSONObject.NULL)
	}

	/**
	 * The module of a CREATE VIRTUAL TABLE statement: the name after the table's name and USING, without the quotes SQLite
	 * allows around it, or null. Read with SQLite's token rules (sqlite_master keeps the text as written): comments may sit
	 * wherever a space may, and a bare name may hold any non-ASCII character or a `$` after its first, so a quoted table
	 * name holding "USING" is not read as the module.
	 */
	private fun virtualModule(sql: String?): String? {
		if (sql == null) return null
		val tokens = SqlTokens(sql)
		for (keyword in listOf("CREATE", "VIRTUAL", "TABLE")) if (!tokens.next().isKeyword(keyword)) return null
		var name = tokens.next()
		if (name.isKeyword("IF")) {
			if (!tokens.next().isKeyword("NOT") || !tokens.next().isKeyword("EXISTS")) return null
			name = tokens.next()
		}
		if (name?.name == null) return null
		var after = tokens.next()
		if (after?.punctuation == '.') {
			if (tokens.next()?.name == null) return null
			after = tokens.next()
		}
		if (!after.isKeyword("USING")) return null
		return tokens.next()?.name
	}

	/** One token: a name (bare or quoted; [bare] says which) or one punctuation character. */
	private class SqlToken(
		val name: String?,
		val bare: Boolean,
		val punctuation: Char?,
	)

	private fun SqlToken?.isKeyword(word: String) = this != null && bare && name.equals(word, ignoreCase = true)

	/** Names and punctuation of SQL text as SQLite's tokenizer splits them, skipping spaces and comments. */
	private class SqlTokens(
		private val sql: String,
	) {
		private var at = 0

		/** The next token, or null at the end or inside an unterminated quote. */
		fun next(): SqlToken? {
			skipSpace()
			if (at >= sql.length) return null
			val c = sql[at]
			return when {
				c == '"' || c == '\'' || c == '`' -> {
					quoted(c, c)
				}

				c == '[' -> {
					quoted('[', ']')
				}

				isIdChar(c) && c !in '0'..'9' && c != '$' -> {
					val start = at
					while (at < sql.length && isIdChar(sql[at])) at++
					SqlToken(sql.substring(start, at), bare = true, punctuation = null)
				}

				else -> {
					at++
					SqlToken(null, bare = false, punctuation = c)
				}
			}
		}

		/** A quoted name; the closing quote doubled stands for itself, except in [ ]. */
		private fun quoted(
			open: Char,
			close: Char,
		): SqlToken? {
			val out = StringBuilder()
			at++
			while (at < sql.length) {
				val c = sql[at++]
				if (c != close) {
					out.append(c)
				} else if (open != '[' && at < sql.length && sql[at] == close) {
					out.append(c)
					at++
				} else {
					return SqlToken(out.toString(), bare = false, punctuation = null)
				}
			}
			return null
		}

		private fun skipSpace() {
			while (at < sql.length) {
				when {
					sql[at].isWhitespace() -> {
						at++
					}

					sql.startsWith("--", at) -> {
						val end = sql.indexOf('\n', at)
						at = if (end < 0) sql.length else end + 1
					}

					sql.startsWith("/*", at) -> {
						val end = sql.indexOf("*/", at + 2)
						at = if (end < 0) sql.length else end + 2
					}

					else -> {
						return
					}
				}
			}
		}

		/** SQLite's IdChar: ASCII letters, digits, `_`, `$`, and every non-ASCII character. */
		private fun isIdChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '$' || c.code >= 0x80
	}

	/**
	 * [name] as the shell names a suggested index (child table, "_", its columns), or with "_2", "_3" and so on added
	 * when the schema already has an object of that name (indexes and tables share one namespace, compared without
	 * ASCII case) or an earlier suggestion in this call took it.
	 */
	private fun freeIndexName(
		call: Call,
		path: String,
		name: String,
		suggested: MutableSet<String>,
		limits: QueryLimits,
	): String {
		// SQLite folds only ASCII letters in names
		fun folded(s: String) = String(CharArray(s.length) { i -> s[i].let { if (it in 'A'..'Z') it + 32 else it } })

		fun taken(candidate: String) =
			folded(candidate) in suggested ||
				runChecked(
					call,
					path,
					"SELECT 1 FROM sqlite_master WHERE name = ? COLLATE NOCASE",
					Bind(listOf(candidate), null),
					0,
					limits,
				).rows.isNotEmpty()
		var candidate = name
		var n = 1
		while (taken(candidate)) candidate = "${name}_${++n}"
		suggested += folded(candidate)
		return candidate
	}

	/** One step of a dump: statements known up front, or a table's rows as INSERTs (see [dump]). */
	private sealed class DumpUnit {
		class Fixed(
			val statements: List<String>,
			/** Indexes into [statements] of those cut at the statement limit. */
			val cut: Set<Int> = emptySet(),
		) : DumpUnit()

		class Rows(
			val table: String,
		) : DumpUnit()
	}

	/**
	 * A TEXT key value as its bytes in the database's encoding (CAST AS BLOB), bound back as CAST(? AS TEXT): as a
	 * String, invalid UTF-8 or a lone UTF-16 surrogate would come back as other bytes, and the page would start elsewhere.
	 */
	private class TextBytes(
		val bytes: ByteArray,
	)

	/** Where a dump page starts: a step, and in it a statement or row count, or the key of the last row written. */
	private class DumpCursor(
		val unit: Int,
		val offset: Long,
		val after: List<Any?>?,
	) {
		/** Version 2, JSON: {"v":2,"unit":u} and "offset":n, or "after":[key values, each tagged with its type]. */
		fun encode(): String {
			val o = JSONObject().put("v", 2).put("unit", unit)
			if (after != null) o.put("after", JSONArray(after.map { encodeValue(it) })) else o.put("offset", offset)
			return o.toString()
		}

		companion object {
			private const val BAD = "cursor must be a next_cursor from dump."

			fun decode(text: String): DumpCursor {
				// version 1 was "unit.offset", an offset into rows that are now paged by key
				if (Regex("[0-9]+\\.[0-9]+").matches(text)) {
					throw McpToolError("This cursor is from an older version of dump, which paged differently; start again without cursor.")
				}
				val o =
					try {
						JSONObject(text)
					} catch (e: JSONException) {
						throw McpToolError(BAD)
					}

				fun whole(key: String) = (o.opt(key) as? Number)?.takeIf { it is Int || it is Long }?.toLong()
				val unit = whole("unit")
				val offset = whole("offset")
				val after = o.opt("after") as? JSONArray
				if (whole("v") != 2L || unit == null || unit !in 0..Int.MAX_VALUE || (offset == null) == (after == null) ||
					(offset != null && offset < 0)
				) {
					throw McpToolError(BAD)
				}
				return DumpCursor(unit.toInt(), offset ?: 0, after?.let { a -> (0 until a.length()).map { decodeValue(a.opt(it)) } })
			}

			private fun encodeValue(v: Any?): String =
				when (v) {
					null -> "n"

					is Long -> "i$v"

					// Double.toString reads back as the same double
					is Double -> "r$v"

					is TextBytes -> "t" + hex(v.bytes)

					is ByteArray -> "b" + hex(v)

					else -> error("not a SQLite value: $v")
				}

			private fun decodeValue(v: Any?): Any? {
				val s = v as? String ?: throw McpToolError(BAD)
				val rest = s.drop(1)
				return when (s.firstOrNull()) {
					'n' -> if (rest.isEmpty()) null else throw McpToolError(BAD)
					'i' -> rest.toLongOrNull() ?: throw McpToolError(BAD)
					'r' -> rest.toDoubleOrNull() ?: throw McpToolError(BAD)
					't' -> TextBytes(unhex(rest) ?: throw McpToolError(BAD))
					'b' -> unhex(rest) ?: throw McpToolError(BAD)
					else -> throw McpToolError(BAD)
				}
			}

			private fun unhex(s: String): ByteArray? {
				if (s.length % 2 != 0) return null
				val out = ByteArray(s.length / 2)
				for (i in out.indices) {
					val hi = Character.digit(s[2 * i], 16)
					val lo = Character.digit(s[2 * i + 1], 16)
					if (hi < 0 || lo < 0) return null
					out[i] = ((hi shl 4) or lo).toByte()
				}
				return out
			}
		}
	}

	/**
	 * sqlite3's .dump: the plan is rebuilt from the schema on every page, and the cursor ([DumpCursor]) names the step
	 * and where in it to start: a statement index, or for a table's rows the key of the last row written, so a page
	 * starts with `WHERE key > ?` and costs the same wherever it is in the table.
	 */
	private fun dump(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val path = checkedPath(call, args)
		val only =
			when (val v = args.opt("table")) {
				null, JSONObject.NULL -> null
				is String -> v
				else -> throw McpToolError("table must be a string.")
			}
		val cursor =
			when (val v = args.opt("cursor")) {
				null, JSONObject.NULL -> DumpCursor(0, 0, null)
				is String -> DumpCursor.decode(v)
				else -> throw McpToolError("cursor must be a string.")
			}
		val limits = QueryLimits(MAX_ROWS, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)
		val schemaLimits = QueryLimits(MAX_ROWS, DUMP_STATEMENT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)

		// SQLite compares names without ASCII case, so table "orders" finds Orders (and a dump uses the stored name after)
		fun tablesOf(names: List<String>?): QueryResult {
			val filter = if (names != null) " AND name COLLATE NOCASE IN (${names.joinToString(",") { "?" }})" else ""
			return runChecked(
				call,
				path,
				"SELECT name, sql FROM sqlite_master WHERE type = 'table' AND sql NOT NULL$filter ORDER BY name = 'sqlite_sequence', rowid",
				if (names != null) Bind(names, null) else Bind.NONE,
				0,
				schemaLimits,
			)
		}

		var tables = tablesOf(only?.let { listOf(it) })
		if (tables.hasMore) {
			throw McpToolError(
				if (tables.rows.size < MAX_ROWS) {
					"The CREATE statements of the tables come to more than ${MAX_TOTAL_BYTES / (1024 * 1024)} MiB; " +
						"dump them one at a time with table."
				} else {
					"The database has more than $MAX_ROWS tables; dump them one at a time with table."
				},
			)
		}
		if (only != null && tables.rows.isEmpty()) throw McpToolError("No table named \"$only\".")
		// a cut name would be written, and its rows read, as another table
		if (tables.rows.indices.any { tables.isTruncated(it, 0) }) {
			throw McpToolError(
				"The database has a table name longer than ${DUMP_STATEMENT_BYTES / (1024 * 1024)} MiB, which dump cannot write.",
			)
		}
		val table = only?.let { tables.rows[0][0] as String }
		// The shell's .dump of a virtual table leaves its shadow tables out; they are needed to restore it, so they come too.
		// SQLite names a shadow table after its virtual table and "_" (type 'shadow' in table_list, from 3.37).
		var named = table?.let { listOf(it) }
		if (table != null && isVirtualTable(tables.rows[0][1] as String)) {
			val shadowList =
				runChecked(
					call,
					path,
					"SELECT name FROM pragma_table_list WHERE schema = 'main' AND type = 'shadow' " +
						"AND substr(name, 1, length(?) + 1) = ? || '_' ORDER BY name",
					Bind(listOf(table, table), null),
					0,
					// names, with the same per-value limit as the tables' names above
					schemaLimits,
				)
			// a dump without some of them would restore a broken virtual table
			if (shadowList.hasMore) {
				throw McpToolError("Virtual table \"$table\" has more than $MAX_ROWS shadow tables; dump cannot list them all.")
			}
			if (shadowList.rows.indices.any { shadowList.isTruncated(it, 0) }) {
				throw McpToolError(
					"Virtual table \"$table\" has a shadow table name longer than ${DUMP_STATEMENT_BYTES / (1024 * 1024)} MiB, " +
						"which dump cannot write.",
				)
			}
			val shadows = shadowList.rows.map { it[0] as String }
			if (shadows.isNotEmpty()) {
				named = listOf(table) + shadows
				tables = tablesOf(named)
				if (tables.hasMore) {
					throw McpToolError(
						if (tables.rows.size < MAX_ROWS) {
							"The CREATE statements of virtual table \"$table\" and its shadow tables come to more than " +
								"${MAX_TOTAL_BYTES / (1024 * 1024)} MiB."
						} else {
							"Virtual table \"$table\" and its shadow tables are more than $MAX_ROWS tables; dump cannot list them all."
						},
					)
				}
			}
		}
		val units = mutableListOf<DumpUnit>(DumpUnit.Fixed(listOf("PRAGMA foreign_keys=OFF;", "BEGIN TRANSACTION;")))
		var writableSchema = false
		for ((r, row) in tables.rows.withIndex()) {
			val name = row[0] as String
			val sql = row[1] as String
			val cutSql = tables.isTruncated(r, 1)
			when {
				name == "sqlite_sequence" -> {
					units += DumpUnit.Fixed(listOf("DELETE FROM sqlite_sequence;"))
					units += DumpUnit.Rows(name)
				}

				name == "sqlite_stat1" -> {
					units += DumpUnit.Fixed(listOf("ANALYZE sqlite_schema;"))
					units += DumpUnit.Rows(name)
				}

				name.startsWith("sqlite_") -> {}

				isVirtualTable(sql) -> {
					// As the shell does: its shadow tables are dumped as tables, so it must not be created again.
					val statements = mutableListOf<String>()
					if (!writableSchema) statements += "PRAGMA writable_schema=ON;"
					writableSchema = true
					statements +=
						"INSERT INTO sqlite_schema(type,name,tbl_name,rootpage,sql) VALUES('table'," +
						"${ShellFormat.sqlLiteral(name)},${ShellFormat.sqlLiteral(name)},0,${ShellFormat.sqlLiteral(sql)});"
					units += DumpUnit.Fixed(statements, if (cutSql) setOf(statements.lastIndex) else emptySet())
				}

				else -> {
					units += DumpUnit.Fixed(listOf("$sql;"), if (cutSql) setOf(0) else emptySet())
					units += DumpUnit.Rows(name)
				}
			}
		}
		val others =
			runChecked(
				call,
				path,
				"SELECT sql FROM sqlite_master WHERE sql NOT NULL AND type IN ('index', 'trigger', 'view')" +
					// a trigger's tbl_name is the table's name as its CREATE TRIGGER wrote it, in any case
					(if (named != null) " AND tbl_name COLLATE NOCASE IN (${named.joinToString(",") { "?" }})" else "") + " ORDER BY rowid",
				if (named != null) Bind(named, null) else Bind.NONE,
				0,
				schemaLimits,
			)
		if (others.hasMore) {
			throw McpToolError(
				if (others.rows.size < MAX_ROWS) {
					"The CREATE statements of the indexes, triggers and views come to more than ${MAX_TOTAL_BYTES / (1024 * 1024)} MiB; " +
						"dump one table at a time."
				} else {
					"The database has more than $MAX_ROWS indexes, triggers and views; dump one table at a time."
				},
			)
		}
		val tail = others.rows.map { "${it[0]};" }.toMutableList()
		val tailCut =
			others.rows.indices
				.filter { others.isTruncated(it, 0) }
				.toMutableSet()
		if (writableSchema) tail += "PRAGMA writable_schema=OFF;"
		tail += "COMMIT;"
		units += DumpUnit.Fixed(tail, tailCut)

		val out = JSONArray()
		val cut = JSONArray()
		var bytes = 0L
		var unit = cursor.unit
		var offset = cursor.offset
		var after = cursor.after
		while (unit < units.size && out.length() < MAX_ROWS && bytes < MAX_TOTAL_BYTES) {
			when (val u = units[unit]) {
				is DumpUnit.Fixed -> {
					if (after != null) throw McpToolError(DUMP_SCHEMA_CHANGED)
					while (offset < u.statements.size && out.length() < MAX_ROWS && bytes < MAX_TOTAL_BYTES) {
						val st = u.statements[offset.toInt()]
						if (offset.toInt() in u.cut) cut.put(out.length())
						out.put(st)
						bytes += st.length
						offset++
					}
					if (offset < u.statements.size) break
				}

				is DumpUnit.Rows -> {
					val inserts = insertsFor(call, path, u.table, limits)
					val key = inserts.key
					// a cursor made before the table's key changed
					val fits = if (key == null) after == null else offset == 0L && (after == null || after.size == key.size)
					if (!fits) {
						throw McpToolError(DUMP_SCHEMA_CHANGED)
					}
					// the page's last row, whose key the next page starts after
					var last: Pair<QueryResult, Int>? = null
					var more = false
					for ((sql, bind) in inserts.pages(after)) {
						if (out.length() >= MAX_ROWS || bytes >= MAX_TOTAL_BYTES) {
							more = true
							break
						}
						val rows =
							runChecked(
								call,
								path,
								sql,
								Bind(bind, null),
								offset,
								// a BLOB key, or a TEXT key read as its bytes, is read whole up to the statement limit
								QueryLimits(
									MAX_ROWS - out.length(),
									DUMP_STATEMENT_BYTES,
									DUMP_STATEMENT_BYTES,
									(MAX_TOTAL_BYTES - bytes).toInt(),
								),
							)
						rows.rows.forEachIndexed { r, row ->
							if (rows.isTruncated(r, 0) || (!inserts.utf8 && row[1] == 1L)) cut.put(out.length())
							val st = row[0] as? String ?: ""
							out.put(st)
							// and the key, which next_cursor may carry, so the page's cap holds the cursor too
							bytes += st.length + inserts.keyChars(row)
						}
						if (key == null) offset += rows.rows.size
						if (rows.rows.isNotEmpty()) last = rows to rows.rows.lastIndex
						if (rows.hasMore) {
							more = true
							break
						}
					}
					if (more) {
						val end = last
						if (key != null && end != null) {
							if (inserts.keyCut(end.first, end.second)) {
								throw McpToolError(
									"Table \"${u.table}\" has a primary key value longer than " +
										"${DUMP_STATEMENT_BYTES / (1024 * 1024)} MiB, which dump cannot page past.",
								)
							}
							after = inserts.keyOf(end.first.rows[end.second])
						}
						break
					}
				}
			}
			unit++
			offset = 0
			after = null
		}
		val complete = unit >= units.size
		val next = if (complete) null else DumpCursor(unit, offset, after).encode()
		// as the agent sends it back: a JSON string in a request that McpHttp refuses past MAX_BODY_BYTES
		if (next != null && JSONObject.quote(next).length > DUMP_MAX_CURSOR_CHARS) {
			val table = (units[unit] as? DumpUnit.Rows)?.table
			throw McpToolError(
				"Table \"$table\" has a primary key value too long to page past: the next_cursor would be over " +
					"${DUMP_MAX_CURSOR_CHARS / 1024} KiB, more than a request can carry (${McpHttp.MAX_BODY_BYTES / 1024} KiB).",
			)
		}
		return JSONObject()
			.put("sql", out)
			.put("complete", complete)
			.put("next_cursor", next ?: JSONObject.NULL)
			.put("truncated_statements", cut)
	}

	private fun isVirtualTable(createSql: String) = createSql.regionMatches(0, "CREATE VIRTUAL TABLE", 0, 20, ignoreCase = true)

	/**
	 * A column of the key a table's rows are paged by: its SQL name, and the collation and direction of the index that
	 * orders it. [anyType] (a WITHOUT ROWID key; the rowid is always an INTEGER) reads it in two columns: TEXT as its
	 * bytes, other values as they are, then whether it was TEXT.
	 */
	private class KeyColumn(
		val name: String,
		val coll: String?,
		val desc: Boolean,
		val anyType: Boolean,
	) {
		val select get() =
			if (anyType) "CASE WHEN typeof($name) = 'text' THEN CAST($name AS BLOB) ELSE $name END, typeof($name) = 'text'" else name
		val order get() = (if (coll == null) name else "$name COLLATE ${quoteIdentifier(coll)}") + if (desc) " DESC" else ""
	}

	/**
	 * A SELECT that writes each row of a table as an INSERT statement (column 0), then for a UTF-16 database whether
	 * quote() cut its TEXT at a NUL (column 1), then the row's [key] columns ([KeyColumn.select]).
	 */
	private class Inserts(
		private val select: String,
		/** PRAGMA encoding: UTF-8, UTF-16le or UTF-16be. */
		private val encoding: String,
		/** Null when no name reaches the rowid: rows are then paged by offset. */
		val key: List<KeyColumn>?,
		private val orderByOffset: String,
	) {
		val utf8 = encoding == "UTF-8"
		private val keyColumn = if (utf8) 1 else 2

		/** About the characters [row]'s key takes in a next_cursor: hex for its bytes. */
		fun keyChars(row: List<Any?>): Int =
			if (key == null) {
				0
			} else {
				keyOf(row).sumOf {
					when (it) {
						is TextBytes -> 2 * it.bytes.size + 4
						is ByteArray -> 2 * it.size + 4
						else -> 28
					}
				}
			}

		/**
		 * How a TEXT key's bytes are bound. From UTF-8, as a BLOB under CAST(? AS TEXT); from UTF-16, whose bytes a bound
		 * BLOB's CAST would read as UTF-8 (only a literal X'..' is read in the database's encoding), as a String of
		 * their code units, unchecked so a lone surrogate stays, which the engine binds as UTF-16.
		 */
		private fun bound(v: Any?): Any? {
			if (v !is TextBytes) return v
			if (utf8) return v.bytes
			val b = v.bytes
			val be = encoding.equals("UTF-16be", ignoreCase = true)
			return String(
				CharArray(b.size / 2) {
					val hi = b[2 * it + if (be) 0 else 1].toInt() and 0xff
					val lo = b[2 * it + if (be) 1 else 0].toInt() and 0xff
					((hi shl 8) or lo).toChar()
				},
			)
		}

		/** The key of [row], as [pages] takes it. */
		fun keyOf(row: List<Any?>): List<Any?> {
			var c = keyColumn
			return key!!.map { k ->
				val v = row[c]
				if (k.anyType) {
					c += 2
					if (row[c - 1] == 1L) TextBytes(v as? ByteArray ?: ByteArray(0)) else v
				} else {
					c++
					v
				}
			}
		}

		/** Whether a key value of row [r] was cut, so the next page could not start after it. */
		fun keyCut(
			result: QueryResult,
			r: Int,
		): Boolean {
			var c = keyColumn
			return key!!.any { k ->
				val cutHere = result.isTruncated(r, c)
				c += if (k.anyType) 2 else 1
				cutHere
			}
		}

		/**
		 * The queries of a page, to run in order, with their parameters: the table from its start, or the rows after the
		 * key [after], each a SEARCH of the key's index, so no row before them is read. With the index's directions all
		 * the same that is one row value comparison; with mixed ones, as for PRIMARY KEY(a, b DESC), a row value would
		 * not match the index (SQLite sorts each run of equal a), so it is one query a column, deepest first:
		 * a = ?1 AND b < ?2, then a > ?1.
		 */
		fun pages(after: List<Any?>?): List<Pair<String, List<Any?>>> {
			if (key == null) return listOf(select + orderByOffset to emptyList())
			val orderBy = " ORDER BY " + key.joinToString(", ") { it.order }
			if (after == null) return listOf(select + orderBy to emptyList())
			val bind = after.map { bound(it) }

			// The COLLATE goes on the parameter: on the column it keeps SQLite from searching the index.
			fun param(i: Int) =
				(if (after[i] is TextBytes && utf8) "CAST(? AS TEXT)" else "?") +
					(key[i].coll?.let { " COLLATE ${quoteIdentifier(it)}" } ?: "")

			fun op(i: Int) = if (key[i].desc) " < " else " > "
			if (key.all { it.desc == key[0].desc }) {
				val where =
					if (key.size == 1) {
						key[0].name + op(0) + param(0)
					} else {
						key.joinToString(", ", "(", ")") { it.name } + op(0) + key.indices.joinToString(", ", "(", ")") { param(it) }
					}
				return listOf("$select WHERE $where$orderBy" to bind)
			}
			return key.indices.reversed().map { i ->
				val where = (0 until i).map { "${key[it].name} = ${param(it)}" } + (key[i].name + op(i) + param(i))
				"$select WHERE ${where.joinToString(" AND ")}$orderBy" to bind.take(i + 1)
			}
		}
	}

	/**
	 * The SELECT that writes each row of [table] as an INSERT statement, ordered by a key that pages resume after: the
	 * rowid, or a WITHOUT ROWID table's primary key with its collations. quote() writes literals that read back the
	 * same (a REAL that would not, with %!.15g, gets more digits). Generated columns are left out, with a column list,
	 * as the shell does.
	 */
	private fun insertsFor(
		call: Call,
		path: String,
		table: String,
		limits: QueryLimits,
	): Inserts {
		// every column, not a page of them: a cut list would write INSERTs short of values
		val xinfo =
			runChecked(
				call,
				path,
				"SELECT name, hidden FROM pragma_table_xinfo(?)",
				Bind(listOf(table), null),
				0,
				limits.copy(maxRows = MAX_TABLE_COLUMNS),
			)
		if (xinfo.hasMore) throw McpToolError("Table \"$table\" has more than $MAX_TABLE_COLUMNS columns.")
		// a cut name would be quoted as another identifier, or with SQLITE_DQS read as a string value
		if (xinfo.rows.indices.any { xinfo.isTruncated(it, 0) }) {
			throw McpToolError("Table \"$table\" has a column name longer than ${limits.maxTextBytes} bytes, which dump cannot write.")
		}
		val all = xinfo.rows
		// hidden 2 and 3: a virtual and a stored generated column
		val columns = all.filter { it[1] != 2L && it[1] != 3L }.map { it[0] as String }
		val withoutRowid =
			runChecked(
				call,
				path,
				"SELECT wr FROM pragma_table_list WHERE schema = 'main' AND name = ?",
				Bind(listOf(table), null),
				0,
				limits,
			).rows
				.firstOrNull()
				?.firstOrNull() == 1L
		// hex() gives the bytes in the database's encoding, and the CAST reads them in the restoring database's, which is
		// UTF-8 unless set otherwise: from a UTF-16 database a NUL is cut as by the shell rather than the text garbled
		val encoding = runChecked(call, path, "PRAGMA encoding", Bind.NONE, 0, limits).rows.firstOrNull()?.firstOrNull() as? String
		val utf8 = encoding == "UTF-8"
		val target =
			quoteIdentifier(table) +
				if (columns.size < all.size) {
					"(" + columns.joinToString(",") { quoteIdentifier(it) } + ")"
				} else {
					""
				}

		// SQLite refuses an expression nested deeper than 1000 (SQLITE_MAX_EXPR_DEPTH), which one chain of || reaches
		// at about 500 columns: past DUMP_COLUMN_GROUP columns, each group is a chain of its own, in parentheses.
		fun grouped(
			separator: String,
			term: (String) -> String,
		) = columns.chunked(DUMP_COLUMN_GROUP).joinToString(separator) { group ->
			val chain = group.joinToString(separator) { term(quoteIdentifier(it)) }
			if (columns.size > DUMP_COLUMN_GROUP) "($chain)" else chain
		}
		val values = grouped(" || ',' || ") { if (utf8) dumpValue(it) else "quote($it)" }
		// Not from UTF-8, quote() cuts TEXT at a NUL: a second column says so, and dump lists the statement as cut.
		val nulCut = if (utf8) "" else ", " + grouped(" OR ") { "(typeof($it) = 'text' AND instr($it, char(0)) > 0)" }
		val key: List<KeyColumn>? =
			if (withoutRowid) {
				runChecked(
					call,
					path,
					"SELECT x.name, x.coll, x.desc FROM pragma_index_list(?) AS l, pragma_index_xinfo(l.name) AS x " +
						"WHERE l.origin = 'pk' AND x.key ORDER BY x.seqno",
					Bind(listOf(table), null),
					0,
					limits.copy(maxRows = MAX_TABLE_COLUMNS),
				).rows
					.map { KeyColumn(quoteIdentifier(it[0] as String), it[1] as String, it[2] == 1L, anyType = true) }
					.ifEmpty { null }
			} else {
				// A column of any of these names hides the rowid behind it; with all three taken, rows are paged by offset.
				listOf("_rowid_", "rowid", "oid")
					.firstOrNull { name -> all.none { (it[0] as String).equals(name, ignoreCase = true) } }
					?.let { listOf(KeyColumn(it, null, desc = false, anyType = false)) }
			}
		val keyList = key?.joinToString("") { ", ${it.select}" } ?: ""
		val head = ShellFormat.sqlLiteral("INSERT INTO $target VALUES(")
		return Inserts(
			"SELECT $head || $values || ');'$nulCut$keyList FROM ${quoteIdentifier(table)}",
			encoding ?: "",
			key,
			// ponytail: offset paging re-reads every row before the page (O(n^2) for a dump); only a table whose columns
			// take all three rowid names gets it, ordered by its _rowid_ column as before
			if (withoutRowid) "" else " ORDER BY _rowid_",
		)
	}

	/**
	 * A column's value in a dump's INSERT from a UTF-8 database: quote(), except TEXT with a NUL in it, which quote() cuts
	 * at the NUL (as the shell's .dump does), is written as its bytes cast back to TEXT. That reads back the same into a
	 * UTF-8 database, SQLite's default.
	 */
	private fun dumpValue(column: String) =
		"CASE WHEN typeof($column) = 'text' AND instr($column, char(0)) THEN 'CAST(X''' || hex($column) || ''' AS TEXT)' " +
			"ELSE quote($column) END"

	/**
	 * The per-value limit for [sql]: the engine always returns a first row whole, so it is lowered with the column
	 * count, which a LIMIT 0 wrapper gives without running the statement (SQLite stops before its first step). A
	 * statement that cannot be wrapped (PRAGMA, EXPLAIN) fails to prepare in the wrapper with SQLite's generic error
	 * (code 1), and is then asked for its first row: one, as the engine refuses a limit of 0 rows. A statement that does
	 * not prepare at all fails that second try with its own error, as query would report it. Any other failure of the
	 * wrapper (the time limit, an unknown database) is reported as it is.
	 */
	private fun exportCellBytes(
		call: Call,
		args: JSONObject,
		sql: String,
		bind: Bind,
	): Int {
		val probe = QueryLimits(1, MAX_TEXT_BYTES, MAX_BLOB_BYTES, MAX_TOTAL_BYTES)
		val wrapped = "SELECT * FROM (\n${sql.trimEnd { it == ';' || it.isWhitespace() }}\n) LIMIT 0"
		val columns =
			try {
				run(call, args, wrapped, bind, 0, probe).columns.size
			} catch (e: McpToolError) {
				if (e.details?.optInt("sqlite_code", -1)?.and(0xff) != DebugEngineException.SQLITE_ERROR) throw e
				run(call, args, sql, bind, 0, probe).columns.size
			}
		return (MAX_TOTAL_BYTES / columns.coerceAtLeast(1)).coerceIn(MAX_TEXT_BYTES, EXPORT_VALUE_BYTES)
	}

	private fun export(
		call: Call,
		args: JSONObject,
	): JSONObject {
		val sql = stringArg(args, "sql")
		val format = stringArg(args, "format")
		if (format != "csv" && format != "insert") throw McpToolError("format must be csv or insert.")
		val table =
			when (val v = args.opt("table")) {
				null, JSONObject.NULL -> "table"
				is String -> v
				else -> throw McpToolError("table must be a string.")
			}
		val header =
			when (val v = args.opt("header")) {
				null, JSONObject.NULL -> true
				is Boolean -> v
				else -> throw McpToolError("header must be true or false.")
			}
		val offset = intArg(args, "offset", 0, 0, Long.MAX_VALUE)
		val maxRows = intArg(args, "max_rows", DEFAULT_MAX_ROWS.toLong(), 1, MAX_ROWS.toLong()).toInt()
		val bind = bindArgs(args)
		val cellBytes = exportCellBytes(call, args, sql, bind)
		val result = run(call, args, sql, bind, offset, QueryLimits(maxRows, cellBytes, cellBytes, MAX_TOTAL_BYTES))
		val text = StringBuilder()
		if (format == "csv") {
			if (header && offset == 0L) text.append(result.columns.joinToString(",") { ShellFormat.csvField(it) }).append("\r\n")
			for (row in result.rows) text.append(row.joinToString(",") { ShellFormat.csvField(it) }).append("\r\n")
		} else {
			for (row in result.rows) {
				text.append("INSERT INTO ").append(quoteIdentifier(table)).append(" VALUES(")
				text.append(row.joinToString(",") { ShellFormat.sqlLiteral(it) }).append(");\n")
			}
		}
		val out =
			JSONObject()
				.put("text", text.toString())
				.put("row_count", result.rows.size)
				.put("offset", encodeLong(offset))
				.put("has_more", result.hasMore)
				.put("truncated_cells", result.truncatedCells)
		if (result.hasMore) out.put("next_offset", encodeLong(offset + result.rows.size))
		return out
	}

	private fun getEvents(args: JSONObject): JSONObject {
		val after = intArg(args, "after", 0, 0, Long.MAX_VALUE)
		val run =
			when (val v = args.opt("run")) {
				null, JSONObject.NULL -> null
				is String -> v
				else -> throw McpToolError("run must be a string.")
			}
		val includeRows =
			when (val v = args.opt("include_rows")) {
				null, JSONObject.NULL -> true
				is Boolean -> v
				else -> throw McpToolError("include_rows must be true or false.")
			}
		val otherRun = run != null && run != engine.runId
		synchronized(stateLock) {
			lastEventsCallMs = clock()
			setRowCaptureLocked(includeRows)
			if (!clientConnected) {
				engine.setClientConnected(true)
				clientConnected = true
				scheduleIdleCheck()
			}
		}
		val batch =
			try {
				engine.readEvents(if (otherRun) 0 else after, EVENT_BATCH_BYTES)
			} catch (e: DebugEngineException) {
				throw engineError(e)
			}
		val events = JSONArray()
		for (e in batch.events) {
			if (e.kind == EventKind.ROW && !includeRows) continue
			events.put(encodeEvent(e))
		}
		return JSONObject()
			.put("run", engine.runId)
			.put("reset", otherRun || batch.reset)
			.put("next", encodeLong(batch.next))
			.put("dropped", encodeLong(batch.dropped))
			.put("events", events)
	}

	private fun encodeEvent(e: Event): JSONObject {
		val out =
			JSONObject()
				.put("seq", encodeLong(e.seq))
				.put("kind", e.kind.name.lowercase())
				.put("connection_id", encodeLong(e.connectionId))
				.put("execution_id", e.executionId?.let { encodeLong(it) } ?: JSONObject.NULL)
				.put("thread_id", encodeLong(e.threadId))
				.put("time_epoch_nanos", encodeLong(e.timeEpochNanos))
				.put("duration_nanos", e.durationNanos?.let { encodeLong(it) } ?: JSONObject.NULL)
				.put("sql", e.sql)
				.put("truncated", e.truncated)
				.put("expanded", e.expanded)
		when (e.kind) {
			EventKind.PROFILE -> {
				out
					.put("rows", e.rows?.let { encodeLong(it) } ?: JSONObject.NULL)
					.put("changes", e.changes?.let { encodeLong(it) } ?: JSONObject.NULL)
					.put("rows_cut", e.rowsCut)
					.put("counters", e.counters?.let { encodeCounters(it) } ?: JSONObject.NULL)
			}

			EventKind.ROW -> {
				val row = e.row
				out.put("row_number", e.rows?.let { encodeLong(it) } ?: JSONObject.NULL)
				if (row != null) {
					out
						.put("column_count", row.columnCount)
						.put("values", JSONArray(row.values.mapIndexed { i, v -> encodeValue(v, i in row.cutIndexes) }))
						.put("storage_classes", storageClasses(row.values))
						.put("cut_values", JSONArray(row.cutIndexes.sorted()))
						.put("cut_sizes", JSONArray(row.cutIndexes.sorted().map { row.cutSizes[it] ?: JSONObject.NULL }))
				}
			}

			else -> {}
		}
		return out
	}

	private fun encodeCounters(c: StatementCounters): JSONObject =
		JSONObject()
			.put("full_scan_steps", c.fullScanSteps ?: JSONObject.NULL)
			.put("sorts", c.sorts ?: JSONObject.NULL)
			.put("auto_index_rows", c.autoIndexRows ?: JSONObject.NULL)
			.put("vm_steps", c.vmSteps ?: JSONObject.NULL)

	private fun encodeResult(
		result: QueryResult,
		offset: Long,
	): JSONObject {
		val rows = JSONArray()
		result.rows.forEachIndexed { r, row ->
			rows.put(JSONArray().also { a -> row.forEachIndexed { c, v -> a.put(encodeValue(v, result.isTruncated(r, c))) } })
		}
		val out =
			JSONObject()
				.put("columns", JSONArray(result.columns))
				.put("column_types", JSONArray().also { a -> result.declaredTypes.forEach { a.put(it ?: JSONObject.NULL) } })
				.put("rows", rows)
				.put("storage_classes", JSONArray(result.rows.map { storageClasses(it) }))
				.put("row_count", result.rows.size)
				.put("offset", encodeLong(offset))
				.put("has_more", result.hasMore)
				.put("truncated_cells", result.truncatedCells)
				.put("truncated_cell_indexes", truncatedCellIndexes(result))
		if (result.hasMore) out.put("next_offset", encodeLong(offset + result.rows.size))
		return out
	}

	/** The cut cells as `[row, column]` pairs, the row relative to the rows in [result]. */
	private fun truncatedCellIndexes(result: QueryResult): JSONArray {
		val out = JSONArray()
		val columns = result.columns.size.toLong()
		if (columns == 0L) return out
		for (i in result.truncatedCellIndexes.sorted()) out.put(JSONArray().put((i / columns).toInt()).put((i % columns).toInt()))
		return out
	}

	private fun rowsAsObjects(result: QueryResult): JSONArray {
		val arr = JSONArray()
		result.rows.forEachIndexed { r, row ->
			val o = JSONObject()
			result.columns.forEachIndexed { i, c -> o.put(c, encodeValue(row[i], result.isTruncated(r, i))) }
			arr.put(o)
		}
		return arr
	}

	private fun checkedPath(
		call: Call,
		args: JSONObject,
	): String {
		val path = stringArg(args, "database")
		val known = knownPaths(engine.connections())
		call.locked { dropStaleServerConnections(engine.connections()) }
		if (path !in known) throw unknownDatabase(path, known)
		return path
	}

	private fun knownPaths(live: List<AppConnection>) =
		live
			.filter { !it.closing }
			.map { it.path }
			.filter { it.isNotEmpty() }
			.distinct()

	private fun unknownDatabase(
		path: String,
		known: List<String>,
	) = McpToolError(
		"Unknown database \"$path\": use a path from list_databases that is available.",
		JSONObject().put("available", JSONArray(known)),
	)

	private fun run(
		call: Call,
		args: JSONObject,
		sql: String,
		bind: Bind,
		offset: Long,
		limits: QueryLimits,
	): QueryResult = runChecked(call, checkedPath(call, args), sql, bind, offset, limits)

	private fun runChecked(
		call: Call,
		path: String,
		sql: String,
		bind: Bind,
		offset: Long,
		limits: QueryLimits,
	): QueryResult = withConnection(call, path, writable = false) { it.query(sql, bind.values, bind.names, offset, limits, call.deadline) }

	/** Runs [block] on the cached server connection to [path], opening it if needed, under [lock]. */
	private fun <T> withConnection(
		call: Call,
		path: String,
		writable: Boolean,
		block: (ServerConnection) -> T,
	): T =
		call.locked {
			try {
				val live = engine.connections()
				dropStaleServerConnections(live)
				val conn =
					(if (writable) writableConnections else serverConnections)
						.getOrPut(path) {
							// checkedPath looked at an earlier snapshot: the app may have closed, or begun closing, its
							// last connection to this path since, and the server never opens a database the app doesn't
							// have open. knownPaths skips closing connections too; this re-check covers the gap since its snapshot.
							val ids = live.filter { it.path == path && !it.closing }.map { it.id }.toSet()
							if (ids.isEmpty()) throw unknownDatabase(path, knownPaths(live))
							CachedConnection(engine.openServerConnection(path, writable), ids)
						}.connection
				runningConnection = conn
				try {
					if (stopping) throw stoppingError()
					// A cancel from here on reaches the statement: the engine keeps one that comes before it starts.
					// Once this block is closed no cancel action runs, so clearInterrupt drops any it left behind.
					try {
						call.cancel.onCancel { conn.interrupt() }.use {
							if (call.cancel.cancelled) throw cancelledError()
							block(conn)
						}
					} finally {
						conn.clearInterrupt()
					}
				} finally {
					runningConnection = null
				}
			} catch (e: DebugEngineException) {
				val error = engineError(e)
				// Only an interrupted statement counts as cancelled: one that finished first keeps its own result or error.
				if (e.sqliteCode == DebugEngineException.SQLITE_INTERRUPT && call.cancel.cancelled) throw cancelledError()
				if (e.sqliteCode == DebugEngineException.SQLITE_INTERRUPT && stopping) throw stoppingError()
				// The time limit counts the call's waits for the lock, so a quick query can run out of time
				// behind a slow call: say so, for the agent to retry, not simplify it.
				val waited = call.waitedMs
				if (e.sqliteCode == DebugEngineException.SQLITE_INTERRUPT && waited * 2 >= DEADLINE_MS) {
					throw waitedTooLong(error.message ?: "", waited, error.details)
				}
				throw error
			}
		}

	/**
	 * Closes cached server connections whose file may be gone: after the app deletes and recreates a
	 * database, a connection opened before still reads the old file. A connection is kept while some
	 * app connection to its path that was there when it opened is still open; a path no app connection
	 * has any more, or only new ones, is stale. Call with [lock] held.
	 */
	private fun dropStaleServerConnections(live: List<AppConnection>) {
		for (cache in listOf(serverConnections, writableConnections)) {
			val it = cache.entries.iterator()
			while (it.hasNext()) {
				val (path, cached) = it.next()
				val ids = live.filter { c -> c.path == path && !c.closing }.map { c -> c.id }
				if (ids.none { id -> id in cached.appConnectionIds }) {
					runCatching { cached.connection.close() }
					it.remove()
				}
			}
		}
	}

	private fun engineError(e: DebugEngineException) =
		McpToolError(e.message ?: "SQLite error ${e.sqliteCode}", sqliteCodeDetails(e.sqliteCode))

	private fun stringArg(
		args: JSONObject,
		name: String,
	): String {
		val v = args.opt(name)
		if (v !is String || v.isEmpty()) throw McpToolError("$name is required and must be a non-empty string.")
		return v
	}

	private fun intArg(
		args: JSONObject,
		name: String,
		default: Long,
		min: Long,
		max: Long,
	): Long {
		val v = args.opt(name)
		if (v == null || v == JSONObject.NULL) return default
		val n = v as? Number ?: throw McpToolError("$name must be an integer.")
		// org.json parses a decimal as BigDecimal, not Double
		if (n !is Int && n !is Long && n !is Short && n !is Byte) {
			val d = n.toDouble()
			if (d != Math.floor(d) || d.isInfinite() || Math.abs(d) >= 9.2e18) throw McpToolError("$name must be an integer.")
		}
		val l = n.toLong()
		val upper = if (max == Long.MAX_VALUE) "2^63-1" else max.toString()
		if (l < min || l > max) throw McpToolError("$name must be between $min and $upper.")
		return l
	}

	/** Values to bind: by position when [names] is null, else `names[i]` names the parameter of `values[i]`. */
	private class Bind(
		val values: List<Any?>,
		val names: List<String>?,
	) {
		companion object {
			val NONE = Bind(emptyList(), null)
		}
	}

	private fun bindArgs(args: JSONObject): Bind {
		fun value(
			v: Any?,
			what: String,
		): Any? =
			when (v) {
				null, JSONObject.NULL -> null
				is Int, is Long, is Short -> (v as Number).toLong()
				is Number -> v.toDouble()
				is String -> v
				is Boolean -> if (v) 1L else 0L
				else -> throw McpToolError("$what must be null, a number or a string.")
			}
		return when (val raw = args.opt("args")) {
			null, JSONObject.NULL -> {
				Bind.NONE
			}

			is JSONArray -> {
				Bind((0 until raw.length()).map { i -> value(raw.opt(i), "args[$i]") }, null)
			}

			is JSONObject -> {
				val names =
					raw
						.keys()
						.asSequence()
						.sorted()
						.toList()
				names.forEach { if (it.isEmpty()) throw McpToolError("args has an empty name.") }
				Bind(names.map { value(raw.opt(it), "args.$it") }, names)
			}

			else -> {
				throw McpToolError("args must be an array or an object.")
			}
		}
	}
}

/** Runs the idle check later; a test seam, the real one is [TimerIdleScheduler]. */
internal fun interface IdleScheduler {
	/** Runs [task] once after [delayMs]; the result cancels it. */
	fun schedule(
		delayMs: Long,
		task: Runnable,
	): () -> Unit
}

/** One daemon timer thread per pending check, ended by its cancel. */
private class TimerIdleScheduler : IdleScheduler {
	override fun schedule(
		delayMs: Long,
		task: Runnable,
	): () -> Unit {
		val timer = Timer("sqlite-debugger-idle", true)
		timer.schedule(
			object : TimerTask() {
				override fun run() = task.run()
			},
			delayMs,
		)
		return { timer.cancel() }
	}
}
