package org.appdevforall.sqlitedebugger.engine

/**
 * The JNI entry points of libsqlitedbg.so, registered by name in its JNI_OnLoad (sqlitedbg_jni.c).
 * Signatures there must match these. Only [NativeDebugEngine] calls them.
 */
internal object NativeBridge {
	/** Registers the extension with requery's SQLite. 0 (SQLITE_OK) or the SQLite code; -1 if libsqlite3x.so is not loaded. */
	@JvmStatic
	external fun install(): Int

	/** `[LongArray, Array<String>]`: 5 longs per connection (id, readOnly, closing, openedAtNs, openThreadId), and the paths. */
	@JvmStatic
	external fun connections(): Array<Any?>

	/** Fills [buf] with records after [after]; [out] (4 longs) gets next, dropped, the bytes written and reset (0 or 1). */
	@JvmStatic
	external fun readEvents(
		after: Long,
		buf: ByteArray,
		out: LongArray,
	)

	@JvmStatic
	external fun setClientConnected(connected: Boolean)

	/**
	 * Turns row recording on (`maxRowsPerStatement` > 0) or off (0): `sqlitedbg_set_row_capture`. A value
	 * or row limit of 0 takes the extension's default.
	 */
	@JvmStatic
	external fun setRowCapture(
		maxRowsPerStatement: Int,
		maxValueBytes: Int,
		maxRowBytes: Int,
	)

	/** A handle for [query] and [close]. Throws [DebugEngineException]. */
	@JvmStatic
	external fun openServer(
		path: ByteArray,
		writable: Boolean,
	): Long

	/**
	 * `[Array<String>, ArrayList<Array<Any?>>, LongArray, Array<String?>]`: the column names (at most 256 bytes), the rows,
	 * `{truncatedCells, hasMore, then the index of each cut cell}` (row * columns + column), and each
	 * column's declared type (at most 256 bytes). [names] null binds [args] by position; otherwise `names[i]` (UTF-8) names
	 * the parameter `args[i]` goes to. Throws [DebugEngineException].
	 */
	@JvmStatic
	external fun query(
		handle: Long,
		sql: String,
		args: Array<Any?>,
		names: Array<ByteArray>?,
		offset: Long,
		maxRows: Int,
		maxTextBytes: Int,
		maxBlobBytes: Int,
		maxTotalBytes: Int,
		deadlineMillis: Long,
	): Array<Any?>

	/**
	 * One statement that writes (see [ServerConnection.execute]): its RETURNING rows as [query] returns
	 * them, then `{changes, last_insert_rowid}`; the rowid is [Long.MIN_VALUE] when the statement inserted
	 * no row into a rowid table. [names] binds [args] as in [query]. Throws [DebugEngineException].
	 */
	@JvmStatic
	external fun execute(
		handle: Long,
		sql: String,
		args: Array<Any?>,
		names: Array<ByteArray>?,
		maxRows: Int,
		maxTextBytes: Int,
		maxBlobBytes: Int,
		maxTotalBytes: Int,
		deadlineMillis: Long,
	): Array<Any?>

	/**
	 * Index suggestions from SQLite's ext/expert for [sqlUtf8] (one or more statements, UTF-8), which is
	 * prepared but never run, reading [sample] percent of the rows for its estimates:
	 * `[candidates, then sql, indexes and plan for each statement]`. Throws [DebugEngineException].
	 */
	@JvmStatic
	external fun suggestIndexes(
		handle: Long,
		sqlUtf8: ByteArray,
		sample: Int,
		deadlineMillis: Long,
	): Array<String?>

	/**
	 * SQLite's parse tree of [sql], one statement, which is prepared but never run; null for a statement that has
	 * none. [handle] must be a read-only connection. Throws [DebugEngineException], also for a tree over [maxBytes].
	 */
	@JvmStatic
	external fun parseTree(
		handle: Long,
		sql: String,
		maxBytes: Int,
	): String?

	/**
	 * `[IntArray, Array<String?>]`: for each table and column [sql] uses, the ordinal of its [TableVerb], and three strings:
	 * the table, the column or null, and the view, trigger or WITH name that uses it, or null (`sqlitedbg_table_access`). [sqlite3] is an app connection that this
	 * thread is using. Throws [DebugEngineException].
	 */
	@JvmStatic
	external fun tableAccess(
		sqlite3: Long,
		sql: String,
	): Array<Any?>

	/**
	 * For each of [sql]'s first [count] parameters two strings, the table and the column that it is stored in or compared
	 * with: the table is null for a subquery's or WITH name's column, both are if there is none. Null if the app's SQLite
	 * cannot tell. Call it as [tableAccess].
	 */
	@JvmStatic
	external fun parameterColumns(
		sqlite3: Long,
		sql: String,
		count: Int,
	): Array<String?>?

	/**
	 * `[tree, error]` of [sqlUtf8]'s first statement and then `id, parent, detail` for each step of its query plan
	 * ([StatementExplanation]). The statement is compiled but never run. Call it as [tableAccess]. Throws [DebugEngineException] if the app's SQLite cannot print a tree.
	 */
	@JvmStatic
	external fun explainStatement(
		sqlite3: Long,
		sqlUtf8: ByteArray,
		maxBytes: Int,
	): Array<String?>

	/**
	 * How many rows [sqlUtf8], the last statement [sqlite3] ran, inserted, updated or deleted (`sqlitedbg_changed_rows`),
	 * or -1 if it is no such statement. Call it as [tableAccess].
	 */
	@JvmStatic
	external fun changedRows(
		sqlite3: Long,
		sqlUtf8: ByteArray,
	): Long

	/** [AppLocks.trackChanges]. Call it as [tableAccess]. */
	@JvmStatic
	external fun trackChanges(
		sqlite3: Long,
		on: Boolean,
	)

	/**
	 * Runs one statement of the user's on the app's connection: a query, or with [writes] an INSERT, UPDATE, DELETE or REPLACE
	 * inside the open transaction. Returns what [execute] does, with the changes that the table changed_rows lacks as a third count.
	 * [sqlUtf8] is [sql] again. Call it as [tableAccess], with no statement running. [interrupt] reaches a query.
	 *
	 * @throws DebugEngineException also if SQLite then rolled the transaction back, which [transaction] tells.
	 */
	@JvmStatic
	external fun runAsGuest(
		sqlite3: Long,
		sql: String,
		sqlUtf8: ByteArray,
		args: Array<Any?>,
		names: Array<ByteArray>?,
		offset: Long,
		maxRows: Int,
		maxTextBytes: Int,
		maxBlobBytes: Int,
		maxTotalBytes: Int,
		deadlineMillis: Long,
		writes: Boolean,
	): Array<Any?>

	/**
	 * Whether [sql] is true: a SELECT of one value, without a table, with [args] for its parameters ([ExpressionSql.evaluate]).
	 * Call it as [tableAccess].
	 */
	@JvmStatic
	external fun evaluate(
		sqlite3: Long,
		sql: String,
		args: Array<Any?>,
	): Boolean

	/** Interrupts what runs on the app's connection [sqlite3], from another thread. It must be open until this returns. */
	@JvmStatic
	external fun interruptApp(sqlite3: Long)

	/** [ExpressionSql.columnType], of names in UTF-8. Call it as [tableAccess]. */
	@JvmStatic
	external fun columnType(
		sqlite3: Long,
		table: ByteArray,
		column: ByteArray,
	): String?

	/** Whether it opened a savepoint for [sqlUtf8] (`sqlitedbg_begin_undo`): [AppLocks.beginUndo]. Call it as [tableAccess]. */
	@JvmStatic
	external fun beginUndo(
		sqlite3: Long,
		sqlUtf8: ByteArray,
	): Boolean

	/** Throws [DebugEngineException] if what the statement wrote could not be saved: [AppLocks.endUndo]. */
	@JvmStatic
	external fun endUndo(
		sqlite3: Long,
		undo: Boolean,
	)

	/** The transaction open on [sqlite3], as `SQLITEDBG_TRANSACTION_` bits. This and the next six: [AppLocks]. */
	@JvmStatic
	external fun transaction(sqlite3: Long): Int

	@JvmStatic
	external fun running(sqlite3: Long): Boolean

	@JvmStatic
	external fun pauseWithLocks(begins: Boolean)

	@JvmStatic
	external fun waitOutPauses(
		sqlite3: Long,
		on: Boolean,
	)

	@JvmStatic
	external fun waitedOutMs(sqlite3: Long): Long

	/** Whether [takeMessages] has any to return. */
	@JvmStatic
	external fun keepMessages(on: Boolean)

	/** What SQLite logged on this thread since the last call, or the last few of it, not for the debugger's work; null if nothing. */
	@JvmStatic
	external fun takeMessages(): Array<String>?

	@JvmStatic
	external fun abortTransaction(sqlite3: Long)

	@JvmStatic
	external fun endAbortedTransaction(sqlite3: Long)

	/**
	 * Interrupts the [query] or [suggestIndexes] running on [handle] from another thread. Returns false, doing
	 * nothing, when neither is running on it (also before it has registered its call). [execute] is not reached.
	 */
	@JvmStatic
	external fun interrupt(handle: Long): Boolean

	@JvmStatic
	external fun close(handle: Long)
}
