package org.appdevforall.sqlitedebugger.engine

import java.io.Closeable

/**
 * What the MCP server (ADFA-7136) needs from the SQLite extension (ADFA-7135). The device
 * implementation is a thin JNI layer over `sqlitedbg.h`; JVM tests use a fake. Every call may
 * block briefly and must not run on the main thread.
 */
interface DebugEngine {
	/**
	 * An opaque string that stays the same for the life of the app process and differs in each process
	 * (random, never repeated after a restart). The event numbers start again at 1 in a new process, so a
	 * client keeps this with its [EventBatch.next] to tell a cursor of an earlier process from one of this.
	 */
	val runId: String

	/** The app's connections SQLite has not yet freed, oldest first. Server connections are not listed. */
	fun connections(): List<AppConnection>

	/**
	 * Events with [Event.seq] greater than [after], oldest first, up to about [maxBytes] of
	 * native records. Pass [EventBatch.next] as [after] next time; start from 0. An [after] at or past the
	 * next number to be assigned cannot be a cursor of this process: the read starts from 0 and
	 * [EventBatch.reset] is true.
	 */
	fun readEvents(
		after: Long,
		maxBytes: Int,
	): EventBatch

	/** While true, statements are recorded with their bound values written in, and rows if [setRowCapture] is on. */
	fun setClientConnected(connected: Boolean)

	/**
	 * Records the first [maxRowsPerStatement] rows of each statement as [EventKind.ROW] events while a
	 * client is connected; 0 turns it off, as at install. A TEXT value is cut at [maxValueBytes], a longer
	 * BLOB keeps no bytes, and a row's data stops at [maxRowBytes] (`sqlitedbg_set_row_capture`).
	 */
	fun setRowCapture(
		maxRowsPerStatement: Int,
		maxValueBytes: Int,
		maxRowBytes: Int,
	)

	/**
	 * Opens [path] for the server: read-only (an authorizer refuses writes) unless [writable]. Either
	 * way the authorizer refuses transactions, the PRAGMAs that would reach the app's own
	 * connections and every PRAGMA that sets a value, user_version on a writable one excepted (sqlitedbg.h).
	 * Only a path one of [connections] has open may be passed: opening a
	 * database that Android's own SQLite has open, with requery's, can corrupt it (ADFA-7131, Design 3).
	 *
	 * @throws DebugEngineException if SQLite cannot open it, or no app connection has opened yet.
	 */
	fun openServerConnection(
		path: String,
		writable: Boolean,
	): ServerConnection
}

/** A connection the server opened with [DebugEngine.openServerConnection]. Use from one thread at a time, except [interrupt]. */
interface ServerConnection : Closeable {
	/**
	 * Runs [sql], which must hold exactly one statement (trailing semicolons and comments are fine),
	 * with [args] bound (null, [Long], [Double], [String] or [ByteArray]), skips
	 * [offset] rows, and returns at most [QueryLimits.maxRows]. Paging re-runs the statement, so a
	 * later page can differ if the data changed. Stops the statement (sqlite3_interrupt, through a
	 * progress handler on this server connection) once [deadlineMillis] (System.currentTimeMillis
	 * clock) has passed.
	 *
	 * [argNames] null binds [args] by position, `?NNN` by its number; otherwise `argNames[i]` names the
	 * parameter `args[i]` goes to, written as in the SQL (`:id`, `@id`, `$id`, `?3`) or bare (`id`, for
	 * any of `:`, `@` and `$`). Every parameter must get exactly one value and every name must be used.
	 *
	 * @throws DebugEngineException for SQLite errors, SQL with no statement or more than one, a
	 *   refused write, the deadline, or arguments that do not match the SQL's parameters (SQLITE_RANGE).
	 * @throws IllegalArgumentException for invalid arguments, before any native code runs, such as [argNames] not null
	 *   and of a different size from [args], a negative [offset], a [limits] row cap or byte budget not above 0 (or a
	 *   negative cell cap), or a value in [args] of a type it cannot bind (other than null, Long, Int, Short,
	 *   Byte, Double, Float, String and ByteArray).
	 */
	fun query(
		sql: String,
		args: List<Any?>,
		argNames: List<String>?,
		offset: Long,
		limits: QueryLimits,
		deadlineMillis: Long,
	): QueryResult

	/**
	 * Runs [sql], one statement that writes, in autocommit, with [args] bound as in [query] (by name when
	 * [argNames] is not null), and returns the rows it returns within [limits] as [query] does, from the first
	 * row, with no offset: paging would run the write again. Any statement accepted here may return rows, such
	 * as RETURNING or an EXPLAIN of a write, and a statement with no result columns (PRAGMA incremental_vacuum)
	 * runs to its end. Every change is committed however many rows are returned ([ExecuteResult.rows] has
	 * hasMore). Needs a connection opened with
	 * `writable = true`. The statement is stopped, and SQLite rolls it back, once [deadlineMillis] has passed,
	 * or once it has held the write lock for SQLITEDBG_SERVER_NON_WAL_MS (1.5 s), waiting to commit included,
	 * whichever is first: the app's own writes wait for that lock. The limits are best effort, though: a write
	 * cut at the row or size limit is committed in full. A deadline that passes while the statement is prepared
	 * stops it before it starts. A statement that fails, even after rows came back, returns no rows and SQLite
	 * rolls it back, except that FAIL conflict resolution keeps the rows changed before the failing one, which the
	 * error counts, and rows written by triggers or foreign key actions may be kept too, which the error warns of.
	 * A failure building the result after the write finished (an allocation failure) can leave the write
	 * committed, so a failed call is not always safe to retry. Only a [DebugEngineException] built inside JNI says whether the write was
	 * committed or may not have been; an [OutOfMemoryError], such as one while the Kotlin result is built after
	 * JNI returned, does not, so never retry after one without checking the data. A transaction left open on the
	 * connection is rolled back before the statement runs.
	 *
	 * @throws DebugEngineException as [query] does, and for a statement that does not write
	 *   (`sqlite3_stmt_readonly`), a transaction statement, a refused PRAGMA, or a failed commit.
	 * @throws IllegalArgumentException as [query] does, for invalid arguments, such as [argNames] and [args] of
	 *   different sizes, bad [limits], or a value in [args] of a type it cannot bind.
	 */
	fun execute(
		sql: String,
		args: List<Any?>,
		argNames: List<String>?,
		limits: QueryLimits,
		deadlineMillis: Long,
	): ExecuteResult

	/**
	 * Index suggestions for [sql] (one or more statements) from SQLite's ext/expert (`sqlitedbg_expert_run`):
	 * the statements are prepared, never run. [sample] (0 to 100) is the percentage of rows read for the
	 * estimates; at 0 no row of the app's data is read and the suggestions rest on SQLite's default
	 * estimates. Stops at [deadlineMillis] like [query], and, when sampling a database not in WAL mode,
	 * after `SQLITEDBG_SERVER_NON_WAL_MS`.
	 *
	 * @throws DebugEngineException for SQLite errors (SQL that does not prepare, for one) or the deadline.
	 */
	fun suggestIndexes(
		sql: String,
		sample: Int,
		deadlineMillis: Long,
	): IndexSuggestions

	/**
	 * SQLite's own parse tree of [sql], one statement, as text for a person or a model to read: how SQLite took the
	 * statement, before it looks names up. The statement, which can be a write, is prepared but never run. Null
	 * for a statement that has none: only SELECT, INSERT, UPDATE, DELETE and CREATE TABLE ... AS do. Needs a
	 * connection opened with `writable = false`.
	 *
	 * @throws DebugEngineException for SQLite errors, a tree over [maxBytes], or an app whose SQLite can't print one.
	 */
	fun parseTree(
		sql: String,
		maxBytes: Int,
	): String?

	/**
	 * Stops the statement [query] is running, or the analysis of [suggestIndexes], which then throws
	 * [DebugEngineException] with [DebugEngineException.SQLITE_INTERRUPT] (best effort, like the deadline).
	 * Safe from any thread. When neither is running it is kept, and the next one throws at once without
	 * running, so a cancel that comes just before it starts is not lost; [clearInterrupt] drops it.
	 * [execute] is never stopped: a cancelled write runs to its end.
	 */
	fun interrupt()

	/** Drops an [interrupt] that no query has taken, so it cannot stop a later, unrelated query. */
	fun clearInterrupt()
}

data class ExecuteResult(
	/**
	 * The rows the statement itself inserted, updated or deleted, as `sqlite3_changes64` (not those of
	 * triggers or foreign key actions); 0 for a statement that changed no row, such as CREATE TABLE.
	 */
	val changes: Long,
	/**
	 * The rowid of the last row the statement inserted into a rowid table, or null when it inserted none
	 * (an UPDATE, a WITHOUT ROWID table, `INSERT OR IGNORE` that ignored the row). Inserts made by
	 * triggers do not count. A row inserted explicitly with rowid [Long.MIN_VALUE], which SQLite never
	 * assigns itself, reads as null; 0 and other negative rowids are reported.
	 */
	val lastInsertRowid: Long?,
	/**
	 * The rows the statement returned, as [ServerConnection.query] returns rows: those of RETURNING, or of any
	 * other statement accepted that returns rows (an EXPLAIN of a write, say), within the row limit; no columns
	 * when it returns none.
	 */
	val rows: QueryResult = QueryResult(emptyList(), emptyList(), 0, false),
)

data class IndexSuggestions(
	/** The candidate indexes expert weighed, one CREATE INDEX per line with its estimate; null when none. */
	val candidates: String?,
	val statements: List<StatementSuggestion>,
)

data class StatementSuggestion(
	val sql: String,
	/** The CREATE INDEX statements that would help, one per line; null when none would. */
	val indexes: String?,
	/** EXPLAIN QUERY PLAN with those indexes, one line per step. */
	val plan: String?,
)

data class AppConnection(
	/** Unique within the process, never reused. */
	val id: Long,
	/** Empty for an in-memory or temporary database. */
	val path: String,
	val readOnly: Boolean,
	/** The app asked to close it; the close may still fail, so it stays listed until freed. */
	val closing: Boolean,
	val openedAtEpochNanos: Long,
	val openThreadId: Long,
)

enum class EventKind(
	/** The `kind` value in `sqlitedbg_event_record`. */
	val nativeValue: Int,
) {
	/** A statement starts; also each trigger it fires, whose SQL starts with "--". */
	STATEMENT(1),

	/** A statement finished; [Event.durationNanos] is set. */
	PROFILE(2),

	/** The app asked SQLite to close the connection; [Event.sql] is empty. */
	CLOSE(3),

	/**
	 * A statement returned a row, recorded only while a client is connected and row recording is on.
	 * [Event.row] holds its values, [Event.rows] its number in the statement; [Event.sql] is empty.
	 */
	ROW(4),
}

data class Event(
	/** 1, 2, 3...; a gap means events were dropped. */
	val seq: Long,
	val kind: EventKind,
	val connectionId: Long,
	val threadId: Long,
	val timeEpochNanos: Long,
	/** Set for [EventKind.PROFILE] only. */
	val durationNanos: Long?,
	val sql: String,
	/** [sql] was cut at the extension's limit, or for [EventKind.ROW], [row] was (see [RowValues]). */
	val truncated: Boolean,
	/** [sql] has its bound values written in. */
	val expanded: Boolean,
	/**
	 * [EventKind.PROFILE]: the rows the statement returned, recorded or not. [EventKind.ROW]: the row's
	 * number in its statement, from 1. Null otherwise, and for a statement the extension did not see start.
	 */
	val rows: Long? = null,
	/**
	 * [EventKind.PROFILE] of a statement that may write: the rows it changed itself, as
	 * `sqlite3_changes64` counts them (not those changed by triggers); 0 when it changed none. Null for a
	 * read-only statement, for the other kinds, and when the statement had not finished (reset or finalized
	 * part way, or its step returned `SQLITE_BUSY`), as the count is then unknown.
	 */
	val changes: Long? = null,
	/**
	 * [EventKind.PROFILE]: rows went unrecorded while row recording was on, because the statement returned
	 * more than the per-statement limit, or because the producer could not record a row (the byte budget
	 * was below a row header, or an allocation failed).
	 */
	val rowsCut: Boolean = false,
	/** [EventKind.ROW] only: the row's values. */
	val row: RowValues? = null,
	/**
	 * The run of a statement this event belongs to: the [seq] of its [EventKind.STATEMENT] event, on that
	 * event and on the [EventKind.PROFILE] and [EventKind.ROW] events of the run. Null when there is none or
	 * it is unknown, and for [EventKind.CLOSE].
	 */
	val executionId: Long? = null,
	/** [EventKind.PROFILE] only: what the run cost; null when [rows] is, as for a statement not seen to start. */
	val counters: StatementCounters? = null,
)

/**
 * What one run of a statement cost up to its [EventKind.PROFILE] event, triggers included, from
 * `sqlite3_stmt_status`. A counter is null when the app reset it during the run.
 */
data class StatementCounters(
	/** Steps forward in full scans of a table or index: rows read with no index to narrow them. */
	val fullScanSteps: Long?,
	/** Sorts done because no index gave the order. */
	val sorts: Long?,
	/** Rows put in an index SQLite built for this run only, because a join had none. */
	val autoIndexRows: Long?,
	/** Instructions of SQLite's virtual machine: a measure of work that does not vary with the phone's load. */
	val vmSteps: Long?,
)

data class RowValues(
	/** The statement's column count. */
	val columnCount: Int,
	/**
	 * The values kept, in column order: null, [Long], [Double], [String] or [ByteArray]. Fewer than
	 * [columnCount] when the row's data reached its limit.
	 */
	val values: List<Any?>,
	/** Indexes into [values] of TEXT and BLOB values over the value limit: a TEXT keeps a prefix, a BLOB an empty [ByteArray]. */
	val cutIndexes: Set<Int>,
	/**
	 * The whole size in bytes (`sqlite3_column_bytes`) of each value in [cutIndexes], by index. A cut BLOB
	 * keeps no bytes, so this is all that is known of it. Empty when the source does not record sizes.
	 */
	val cutSizes: Map<Int, Int> = emptyMap(),
)

data class EventBatch(
	val events: List<Event>,
	/** Pass as `after` to the next [DebugEngine.readEvents]. */
	val next: Long,
	/** Events after the requested cursor that left the buffer before they were read. */
	val dropped: Long,
	/** The requested cursor was past every event number this process has assigned, so the read started from 0. */
	val reset: Boolean = false,
)

data class QueryLimits(
	val maxRows: Int,
	/** Longer TEXT values are cut at a UTF-8 character boundary and counted in [QueryResult.truncatedCells]. */
	val maxTextBytes: Int,
	/** Longer BLOB values are cut and counted in [QueryResult.truncatedCells]. */
	val maxBlobBytes: Int,
	/**
	 * A bound on the cell bytes of one result, so a wide SELECT cannot exhaust the app's heap: the
	 * TEXT and BLOB bytes kept, plus 8 for each number. Rows are added until the next one would pass
	 * it; the rest is [QueryResult.hasMore]. The first row is always returned.
	 */
	val maxTotalBytes: Int,
) {
	/** Throws [IllegalArgumentException] unless the engine accepts these limits: at least one row, and room for it. */
	fun requireValid() = require(maxRows > 0 && maxTextBytes >= 0 && maxBlobBytes >= 0 && maxTotalBytes > 0) { "bad limits $this" }
}

data class QueryResult(
	/** Each column's name, as `sqlite3_column_name` gives it, cut to at most 256 bytes on a character boundary. */
	val columns: List<String>,
	/** Each value is null, [Long], [Double], [String] or [ByteArray]. Doubles may be NaN or infinite. */
	val rows: List<List<Any?>>,
	val truncatedCells: Int,
	/** More rows follow the last one returned: the row limit or [QueryLimits.maxTotalBytes] was reached. */
	val hasMore: Boolean,
	/**
	 * Which cells were cut, as `row * columns.size + column`: a BLOB of exactly [QueryLimits.maxBlobBytes]
	 * is whole and not listed, one byte more is. [truncatedCells] is its size.
	 */
	val truncatedCellIndexes: Set<Long> = emptySet(),
	/**
	 * Each column's declared type, as `sqlite3_column_decltype` gives it, cut to at most 256 bytes on a
	 * character boundary; null for an expression.
	 */
	val declaredTypes: List<String?> = List(columns.size) { null },
) {
	fun isTruncated(
		row: Int,
		column: Int,
	) = (row.toLong() * columns.size + column) in truncatedCellIndexes
}

class DebugEngineException(
	/** The SQLite result code, or [SQLITE_MISUSE] when no app connection has opened yet. */
	val sqliteCode: Int,
	message: String,
) : Exception(message) {
	companion object {
		/** SQLite's generic error, as for SQL that does not prepare. */
		const val SQLITE_ERROR = 1
		const val SQLITE_AUTH = 23
		const val SQLITE_INTERRUPT = 9
		const val SQLITE_MISUSE = 21
	}
}
