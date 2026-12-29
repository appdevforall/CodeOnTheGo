package org.appdevforall.sqlitedebugger.engine

import io.requery.android.database.sqlite.SQLiteStatementHook

/**
 * [StatementHook] over the class Code on the Go adds to requery's SQLite (`../sqlite-android`, patch 0004).
 * The app brings its own copy of that library, which can be older and lack the class: then [install] throws.
 */
object RequeryStatementHook : StatementHook {
	override fun install(callback: ((database: String, sql: String, args: Array<Any?>?) -> Unit)?) {
		try {
			SQLiteStatementHook.install(callback?.let(::Hook))
		} catch (e: LinkageError) {
			throw BreakpointsUnavailableException("the app's sqlite-android.aar has no statement hook", e)
		}
	}

	private class Hook(
		private val callback: (String, String, Array<Any?>?) -> Unit,
	) : SQLiteStatementHook() {
		override fun beforeStatement(
			databasePath: String,
			sql: String,
			bindArgs: Array<Any?>?,
		) = callback(databasePath, sql, bindArgs)

		override fun rollsBackTransaction(thrown: Throwable) = StatementError.rollsBackTransaction(thrown)
	}
}
