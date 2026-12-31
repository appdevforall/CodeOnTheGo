package org.appdevforall.sqlitedebugger.engine

import io.requery.android.database.sqlite.SQLiteStatementHook

/**
 * [StatementHook] over the class Code on the Go adds to requery's SQLite (`../sqlite-android`, patch 0004).
 * The app brings its own copy of that library, which can be older and lack the class: then [install] throws.
 */
object RequeryStatementHook : StatementHook {
	override fun install(callback: StatementCallback?) {
		try {
			SQLiteStatementHook.install(callback?.let(::Hook))
		} catch (e: LinkageError) {
			throw BreakpointsUnavailableException("the app's sqlite-android.aar has no statement hook", e)
		}
		RoomArrays.armed = callback != null
	}

	private val KINDS =
		mapOf(
			SQLiteStatementHook.RESULT_VALUE to ResultKind.VALUE,
			SQLiteStatementHook.RESULT_CHANGED_ROWS to ResultKind.CHANGED_ROWS,
			SQLiteStatementHook.RESULT_INSERTED_ROW_ID to ResultKind.INSERTED_ROW_ID,
			SQLiteStatementHook.RESULT_ROWS to ResultKind.ROWS,
		)

	private class Hook(
		private val callback: StatementCallback,
	) : SQLiteStatementHook() {
		override fun beforeStatement(
			databasePath: String,
			sql: String,
			bindArgs: Array<Any?>?,
			sqlite3: Long,
		) = callback.before(databasePath, sql, bindArgs, sqlite3)

		override fun afterStatement(
			databasePath: String,
			sql: String,
			sqlite3: Long,
			resultKind: Int,
			result: Long,
			thrown: Throwable?,
		) = callback.after(sqlite3, StatementOutcome(KINDS[resultKind], result, thrown?.toString()))

		override fun statementNotCompiled(
			databasePath: String,
			sql: String,
			sqlite3: Long,
			thrown: Throwable,
		) = callback.notCompiled(databasePath, sql, sqlite3, thrown.toString())

		override fun rollsBackTransaction(thrown: Throwable) = StatementError.rollsBackTransaction(thrown)
	}
}
