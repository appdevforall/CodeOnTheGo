package org.appdevforall.sqlitedebugger.engine

import java.io.File
import java.util.Locale

/**
 * Compares the names in a [TableCondition] with the databases the app has open (ADFA-7872), so that a misspelt one does not
 * wait forever. It opens its own read-only connections, and closes them before it returns.
 */
class TableConditionCheck(
	private val engine: DebugEngine,
	/** System.currentTimeMillis, which [ServerConnection.query]'s deadline is in. */
	private val clock: () -> Long = System::currentTimeMillis,
) {
	/** At most one of them is set, and neither if the names were found. */
	class Result(
		/** Why the condition can never be met: its table exists, and has no such column. */
		val error: String? = null,
		/** With [error]: how to set the condition for a column that is still to come. */
		val wayThrough: String? = null,
		/** Why the condition is not met by any statement now, or could not be checked. */
		val warning: String? = null,
	)

	private class Table(
		val name: String,
		/** Null if they could not be read, or are not needed. */
		val columns: List<String>?,
	)

	/** The paths of the databases [check] looks at now; empty for one in memory. */
	fun databases(includeLibraryDatabases: Boolean): Set<String> =
		engine
			.connections()
			.filterNot { it.closing }
			.map { it.path }
			.filterTo(LinkedHashSet()) { includeLibraryDatabases || File(it).name !in StatementBreakpoints.LIBRARY_DATABASES }

	fun check(
		condition: TableCondition,
		includeLibraryDatabases: Boolean,
	): Result {
		if (condition.name == null && condition.column == null) return Result()
		val deadline = clock() + LIMIT_MS
		val tableNames = mutableSetOf<String>()
		val matching = mutableListOf<Table>()
		var allRead = true
		val paths = databases(includeLibraryDatabases)
		if (paths.isEmpty()) return Result(warning = "The app has no database open now, so the names could not be checked.")
		for (path in paths) {
			// An in-memory database. SQLite would open another one, which is empty.
			if (path.isEmpty()) {
				allRead = false
				continue
			}
			try {
				engine.openServerConnection(path, writable = false).use { connection ->
					val names = connection.strings(TABLES, emptyList(), deadline)
					tableNames += names
					for (name in names) {
						if (condition.name?.matches(name) == false) continue
						matching += Table(name, if (condition.column == null) null else columnsOf(connection, name, deadline))
					}
				}
			} catch (e: DebugEngineException) {
				allRead = false
			}
		}
		if (matching.any { it.columns == null }) allRead = allRead && condition.column == null
		return verdict(condition, tableNames, matching, allRead)
	}

	private fun verdict(
		condition: TableCondition,
		tableNames: Set<String>,
		matching: List<Table>,
		allRead: Boolean,
	): Result {
		val table = condition.name?.pattern
		val column = condition.column
		val unread = if (allRead) "" else " Not every table could be read: one can be locked by a paused statement, or in memory."
		if (matching.isEmpty()) {
			val what = if (table == null) "table" else "table that matches $table"
			val hint = suggestion(table, tableNames)
			if (!allRead) return Result(warning = "No $what was found.$hint$unread")
			return Result(warning = "The app has no $what in an open database now, so nothing pauses yet.$hint")
		}
		if (column == null || matching.any { it.columns?.plus(ROWID)?.any(column::matches) == true }) return Result()
		val columns = matching.flatMapTo(LinkedHashSet()) { it.columns.orEmpty() }
		val hint = suggestion(column.pattern, columns)
		if (table == null || !isPlain(table)) {
			val where = if (table == null) "No table" else "No table that matches $table"
			if (!allRead) return Result(warning = "$where was found with a column that matches ${column.pattern}.$hint$unread")
			return Result(warning = "$where has a column that matches ${column.pattern} now, so nothing pauses yet.$hint")
		}
		val name = matching.first().name
		val list = columns.take(MAX_LISTED).joinToString() + if (columns.size > MAX_LISTED) ", ..." else ""
		return if (allRead) {
			Result(
				error = "Table $name has no column that matches ${column.pattern}.$hint Its columns: $list.",
				wayThrough =
					"If the app is adding the column in a transaction it has not committed, send ($table) as table_pattern.",
			)
		} else {
			Result(warning = "No column that matches ${column.pattern} was found in table $name.$hint$unread")
		}
	}

	/** Null if SQLite cannot read them. */
	private fun columnsOf(
		connection: ServerConnection,
		table: String,
		deadline: Long,
	): List<String>? =
		try {
			connection.strings(COLUMNS, listOf(table), deadline)
		} catch (e: DebugEngineException) {
			null
		}

	private fun ServerConnection.strings(
		sql: String,
		args: List<Any?>,
		deadline: Long,
	): List<String> {
		// Without this, each query on a locked database would wait 3 s more.
		if (clock() >= deadline) throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the check took too long")
		return query(sql, args, null, 0, LIMITS, deadline).rows.mapNotNull { it[0] as? String }
	}

	private fun suggestion(
		pattern: String?,
		names: Collection<String>,
	): String {
		if (pattern == null || !isPlain(pattern)) return ""
		val (name, edits) = names.map { it to editDistance(pattern, it) }.minByOrNull { it.second } ?: return ""
		return if (edits <= (pattern.length + 2) / 3) " Did you mean $name?" else ""
	}

	companion object {
		/** For all databases together. One that is locked takes 3 s to say so. */
		private const val LIMIT_MS = 5_000L

		/** The most columns listed in an error. */
		private const val MAX_LISTED = 50

		private val LIMITS = QueryLimits(maxRows = 10_000, maxTextBytes = 1024, maxBlobBytes = 0, maxTotalBytes = 1 shl 20)

		private const val TABLES =
			"SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name"
		private const val COLUMNS = "SELECT name FROM pragma_table_xinfo(?) ORDER BY cid"

		/** What SQLite reports for a rowid that is not a column, and for UPDATE t SET rowid = x in any table. */
		private const val ROWID = "ROWID"

		/** Whether a pattern is only a name, so that it is met by one table or column. */
		private fun isPlain(pattern: String) = pattern.all { it.isLetterOrDigit() || it == '_' || it == ' ' }

		/** The Levenshtein distance, ignoring case. */
		internal fun editDistance(
			a: String,
			b: String,
		): Int {
			val s = a.lowercase(Locale.ROOT)
			val t = b.lowercase(Locale.ROOT)
			var row = IntArray(t.length + 1) { it }
			for (i in s.indices) {
				val next = IntArray(t.length + 1)
				next[0] = i + 1
				for (j in t.indices) {
					next[j + 1] = minOf(next[j] + 1, row[j + 1] + 1, row[j] + if (s[i] == t[j]) 0 else 1)
				}
				row = next
			}
			return row[t.length]
		}
	}
}
