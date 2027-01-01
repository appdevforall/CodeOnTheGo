package org.appdevforall.sqlitedebugger.engine

/** What SQLite writes to the app's log about the app's statements, for [StatementBreakpoints]. */
interface SqliteMessages {
	/** Starts or stops keeping them for [take]. */
	fun keep(on: Boolean)

	/** Those logged on this thread since the last call, oldest first, or the last few of them. */
	fun take(): List<String>
}

object NativeSqliteMessages : SqliteMessages {
	override fun keep(on: Boolean) = NativeBridge.keepMessages(on)

	override fun take() = NativeBridge.takeMessages()?.asList().orEmpty()
}
