package org.appdevforall.sqlitedebugger.engine

/** What a connection's open transaction holds; all false without one. */
data class TransactionState(
	/** The app began one, and has not ended it. */
	val open: Boolean = false,
	/** It holds a read or a write lock on a database. */
	val locks: Boolean = false,
	/** It holds a write lock, so no other connection can write to that database. */
	val writes: Boolean = false,
)

/**
 * The transactions and locks of the app's connections, for [StatementBreakpoints]. `sqlite3` is a connection's `sqlite3*`,
 * which the calling thread must be using.
 */
interface AppLocks {
	fun transaction(sqlite3: Long): TransactionState

	/** Whether a statement on [sqlite3] has started and not ended, as while an SQL function of the app's runs in it. */
	fun running(sqlite3: Long): Boolean

	/** Reports that a pause begins or ends while its transaction holds a lock. Call it in pairs. */
	fun pauseWithLocks(begins: Boolean)

	/**
	 * With [on], [sqlite3] waits for a lock as long as such a pause lasts, and its own busy timeout starts after it.
	 * Without, it has its plain timeout back.
	 */
	fun waitOutPauses(
		sqlite3: Long,
		on: Boolean,
	)

	/** How long [sqlite3] has waited in all because of such pauses. */
	fun waitedOutMs(sqlite3: Long): Long

	/** Rolls the open transaction back and leaves an empty one, without a lock, for the app to end. */
	fun abortTransaction(sqlite3: Long)

	/** Ends that empty transaction for an app that has none left to end. */
	fun endAbortedTransaction(sqlite3: Long)

	/** With [on] starts a new list of the rows [sqlite3] changes, for [TransactionSql]'s table changed_rows; without, ends it. */
	fun trackChanges(
		sqlite3: Long,
		on: Boolean,
	)

	/**
	 * Lets [endUndo] undo [sql] alone, which [sqlite3] runs next. Outside a transaction it is not saved until then, and keeps its write
	 * lock; [transaction] says that none is open. Returns false for a statement that is no write, or cannot be undone.
	 */
	fun beginUndo(
		sqlite3: Long,
		sql: String,
	): Boolean

	/**
	 * With [undo] takes back what the statement changed, else keeps it. Does nothing if an error has already rolled it back.
	 *
	 * @throws DebugEngineException if SQLite could not save it; then it is undone.
	 */
	fun endUndo(
		sqlite3: Long,
		undo: Boolean,
	)
}

object NativeAppLocks : AppLocks {
	// SQLITEDBG_TRANSACTION_ in sqlitedbg.h
	private const val OPEN = 1
	private const val LOCKS = 2
	private const val WRITES = 4

	override fun transaction(sqlite3: Long): TransactionState {
		val bits = NativeBridge.transaction(sqlite3)
		return TransactionState(bits and OPEN != 0, bits and LOCKS != 0, bits and WRITES != 0)
	}

	override fun running(sqlite3: Long) = NativeBridge.running(sqlite3)

	override fun pauseWithLocks(begins: Boolean) = NativeBridge.pauseWithLocks(begins)

	override fun waitOutPauses(
		sqlite3: Long,
		on: Boolean,
	) = NativeBridge.waitOutPauses(sqlite3, on)

	override fun waitedOutMs(sqlite3: Long) = NativeBridge.waitedOutMs(sqlite3)

	override fun abortTransaction(sqlite3: Long) = NativeBridge.abortTransaction(sqlite3)

	override fun endAbortedTransaction(sqlite3: Long) = NativeBridge.endAbortedTransaction(sqlite3)

	override fun trackChanges(
		sqlite3: Long,
		on: Boolean,
	) = NativeBridge.trackChanges(sqlite3, on)

	override fun beginUndo(
		sqlite3: Long,
		sql: String,
	) = NativeBridge.beginUndo(sqlite3, sql.toByteArray(Charsets.UTF_8))

	override fun endUndo(
		sqlite3: Long,
		undo: Boolean,
	) = NativeBridge.endUndo(sqlite3, undo)
}
