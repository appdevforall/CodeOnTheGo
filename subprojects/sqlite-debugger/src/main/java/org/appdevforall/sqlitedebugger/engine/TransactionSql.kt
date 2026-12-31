package org.appdevforall.sqlitedebugger.engine

class TransactionResult(
	val rows: QueryResult,
	/** As [ExecuteResult.changes]; 0 for a query. */
	val changes: Long,
	/** As [ExecuteResult.lastInsertRowid]. */
	val lastInsertRowid: Long?,
	/** How many changes the table changed_rows lacks because it is full. */
	val changesLeftOut: Long,
)

/**
 * Runs the user's SQL on the app's own connection while a statement of the app's is paused there, so it sees what the open
 * transaction has not saved yet. `sqlite3` is as in [AppLocks].
 */
interface TransactionSql {
	/**
	 * Runs a query, or with [writes] an INSERT, UPDATE, DELETE or REPLACE inside the open transaction. The rest is as in
	 * [ServerConnection.query] and [ServerConnection.execute].
	 *
	 * @throws DebugEngineException also if SQLite then rolled the whole transaction back, as a query can cause too: [AppLocks.transaction]
	 *   tells.
	 */
	fun run(
		sqlite3: Long,
		sql: String,
		args: List<Any?>,
		argNames: List<String>?,
		offset: Long,
		limits: QueryLimits,
		deadlineMillis: Long,
		writes: Boolean,
	): TransactionResult

	/** Stops the query running on [sqlite3]; false if none is. Not a write, which would end the transaction. From any thread. */
	fun interrupt(sqlite3: Long): Boolean
}

object NativeTransactionSql : TransactionSql {
	override fun run(
		sqlite3: Long,
		sql: String,
		args: List<Any?>,
		argNames: List<String>?,
		offset: Long,
		limits: QueryLimits,
		deadlineMillis: Long,
		writes: Boolean,
	): TransactionResult {
		val result =
			NativeBridge.runAsGuest(
				sqlite3,
				sql,
				sql.toByteArray(Charsets.UTF_8),
				Array(args.size) { bindable(args[it]) },
				argNames?.map { it.toByteArray(Charsets.UTF_8) }?.toTypedArray(),
				offset,
				limits.maxRows,
				limits.maxTextBytes,
				limits.maxBlobBytes,
				limits.maxTotalBytes,
				deadlineMillis,
				writes,
			)
		val counts = result[4] as LongArray
		return TransactionResult(rowsOf(result), counts[0], counts[1].takeIf { it != Long.MIN_VALUE }, counts[2])
	}

	override fun interrupt(sqlite3: Long) = NativeBridge.interrupt(sqlite3)
}
