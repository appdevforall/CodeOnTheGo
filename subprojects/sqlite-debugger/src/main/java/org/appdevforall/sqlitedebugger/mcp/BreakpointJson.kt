package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.engine.JavaScriptCondition
import org.appdevforall.sqlitedebugger.engine.StatementExpression
import org.appdevforall.sqlitedebugger.engine.TableCondition
import org.appdevforall.sqlitedebugger.engine.TableVerb
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.regex.PatternSyntaxException

/** A breakpoint as JSON: the arguments of set_breakpoint, which are also what is saved. */
internal object BreakpointJson {
	const val MAX_AUTO_RESUME_SECONDS = 3600L

	const val MAX_SLOWER_THAN_MS = 3_600_000L

	const val MAX_CONDITION_LIMIT_MS = 3_600_000L

	/** The values of if_write_locked. */
	const val PAUSE = "pause"
	const val RECORD = "record"

	/** Of the saved list. Raise it when an older debugger would misread the new form. */
	private const val VERSION = 1

	val VERBS = TableVerb.entries.associateBy { it.name.lowercase(Locale.ROOT) }

	class Condition(
		val sql: Regex?,
		val table: TableCondition?,
		val autoResumeMs: Long?,
		val includeLibraryDatabases: Boolean,
		val recordIfWriteLocked: Boolean,
		val slowerThanMs: Long?,
		val onlyIfFailed: Boolean,
		val rows: LongRange?,
		val atCommit: Boolean,
		val expression: StatementExpression?,
		val javaScript: JavaScriptCondition?,
		val conditionLimitMs: Int,
	)

	/** @throws McpToolError if [args] are not what set_breakpoint takes. */
	fun condition(args: JSONObject): Condition {
		val sql = patternArg(args, "sql_pattern")
		val tableName = patternArg(args, "table_pattern")
		val column = patternArg(args, "column_pattern")
		val verbs = verbsArg(args)
		// 0, below the least allowed, stands for none given. The same for the seconds.
		val slowerThanMs = intArg(args, "slower_than_ms", 0, 1, MAX_SLOWER_THAN_MS)
		val onlyIfFailed = booleanArg(args, "only_if_failed")
		val rows = rowsArg(args)
		if (rows != null && onlyIfFailed) {
			throw McpToolError("A statement that failed has no number of rows, so only_if_failed cannot go with min_rows or max_rows.")
		}
		val atCommit = booleanArg(args, "at_commit")
		if (atCommit && (slowerThanMs != 0L || onlyIfFailed || rows != null)) {
			throw McpToolError(
				"at_commit cannot go with slower_than_ms, only_if_failed, min_rows or max_rows, which stop right after a statement.",
			)
		}
		val expression = expressionArg(args)
		val javaScript = javaScriptArg(args)
		val anyValue = expression != null || javaScript != null
		if (!anyValue && !args.isNull("condition_timeout_ms")) {
			throw McpToolError("condition_timeout_ms is the time limit of expression and javascript, and neither is given.")
		}
		val limitMs = intArg(args, "condition_timeout_ms", Breakpoint.DEFAULT_CONDITION_LIMIT_MS.toLong(), 0, MAX_CONDITION_LIMIT_MS)
		val anyPattern = sql != null || tableName != null || column != null || verbs != null || anyValue
		if (!anyPattern && slowerThanMs == 0L && !onlyIfFailed && rows == null) {
			throw McpToolError(
				"Give a sql_pattern, table_pattern, column_pattern, table_verbs, expression, javascript, slower_than_ms, " +
					"only_if_failed, min_rows or max_rows; sql_pattern .* matches everything.",
			)
		}
		if (column != null && verbs != null && !TableCondition.COLUMN_VERBS.containsAll(verbs)) {
			throw McpToolError("column_pattern works only with the verbs read and update: the others concern whole rows or the table.")
		}
		val allVerbs = if (column == null) TableVerb.entries.toSet() else TableCondition.COLUMN_VERBS
		val table =
			if (tableName == null && column == null && verbs == null) null else TableCondition(tableName, verbs ?: allVerbs, column)
		val seconds = intArg(args, "auto_resume_seconds", 0, 1, MAX_AUTO_RESUME_SECONDS)
		val includeLibraries = booleanArg(args, "include_library_databases")
		val record =
			when (val choice = if (args.isNull("if_write_locked")) PAUSE else stringArg(args, "if_write_locked")) {
				PAUSE -> false
				RECORD -> true
				else -> throw McpToolError("if_write_locked cannot be $choice; use $PAUSE or $RECORD.")
			}
		if (atCommit && record) throw McpToolError("at_commit stops with the write lock held, so if_write_locked must be $PAUSE.")
		return Condition(
			sql,
			table,
			if (seconds == 0L) null else seconds * 1000,
			includeLibraries,
			record,
			if (slowerThanMs == 0L) null else slowerThanMs,
			onlyIfFailed,
			rows,
			atCommit,
			expression,
			javaScript,
			limitMs.toInt(),
		)
	}

	fun encodeList(breakpoints: List<Breakpoint>): String {
		val list =
			breakpoints.map {
				encode(it).put("enabled", it.enabled).put(
					"off_reason",
					it.offReason?.takeIf { _ -> !it.enabled } ?: JSONObject.NULL,
				)
			}
		return JSONObject().put("version", VERSION).put("breakpoints", JSONArray(list)).toString()
	}

	/** @throws Exception of any kind if [text] is not what [encodeList] writes. */
	fun decodeList(text: String): List<Breakpoint> {
		val saved = JSONObject(text)
		val version = saved.getInt("version")
		require(version == VERSION) { "version $version is not known" }
		val list = saved.getJSONArray("breakpoints")
		return (0 until list.length()).map { i ->
			val entry = list.getJSONObject(i)
			val c = condition(entry)
			Breakpoint(
				entry.getLong("id"),
				c.sql,
				c.table,
				c.autoResumeMs,
				c.includeLibraryDatabases,
				c.recordIfWriteLocked,
				entry.getBoolean("enabled"),
				if (entry.isNull("off_reason")) null else entry.getString("off_reason"),
				slowerThanMs = c.slowerThanMs,
				onlyIfFailed = c.onlyIfFailed,
				rows = c.rows,
				atCommit = c.atCommit,
				expression = c.expression,
				javaScript = c.javaScript,
				conditionLimitMs = c.conditionLimitMs,
			)
		}
	}

	fun encode(b: Breakpoint) =
		JSONObject()
			.put("id", b.id)
			.put("sql_pattern", b.sqlPattern?.pattern ?: JSONObject.NULL)
			.put("table_pattern", b.table?.name?.pattern ?: JSONObject.NULL)
			.put("column_pattern", b.table?.column?.pattern ?: JSONObject.NULL)
			.put("table_verbs", b.table?.let { JSONArray(it.verbs.map(::name)) } ?: JSONObject.NULL)
			.put("expression", b.expression?.text ?: JSONObject.NULL)
			.put("javascript", b.javaScript?.text ?: JSONObject.NULL)
			.put("condition_timeout_ms", if (b.expression == null && b.javaScript == null) JSONObject.NULL else b.conditionLimitMs)
			.put("slower_than_ms", b.slowerThanMs ?: JSONObject.NULL)
			.put("only_if_failed", b.onlyIfFailed)
			.put("min_rows", b.rows?.first ?: JSONObject.NULL)
			.put("max_rows", b.rows?.last?.takeIf { it != Long.MAX_VALUE } ?: JSONObject.NULL)
			.put("at_commit", b.atCommit)
			.put("auto_resume_seconds", b.autoResumeMs?.let { it / 1000 } ?: JSONObject.NULL)
			.put("include_library_databases", b.includeLibraryDatabases)
			.put("if_write_locked", if (b.recordIfWriteLocked) RECORD else PAUSE)

	fun name(verb: TableVerb) = verb.name.lowercase(Locale.ROOT)

	private fun patternArg(
		args: JSONObject,
		name: String,
	): Regex? {
		if (args.isNull(name)) return null
		val text = stringArg(args, name)
		if (text.isBlank()) throw McpToolError("$name is blank; leave it out, or use .* to match anything.")
		return try {
			Regex(text, RegexOption.IGNORE_CASE)
		} catch (e: PatternSyntaxException) {
			throw McpToolError("$name is not a valid regular expression: ${e.description} near index ${e.index}.")
		}
	}

	private fun expressionArg(args: JSONObject): StatementExpression? {
		if (args.isNull("expression")) return null
		return try {
			StatementExpression.parse(stringArg(args, "expression"))
		} catch (e: IllegalArgumentException) {
			throw McpToolError("expression ${e.message}")
		}
	}

	private fun javaScriptArg(args: JSONObject): JavaScriptCondition? {
		if (args.isNull("javascript")) return null
		return try {
			JavaScriptCondition(stringArg(args, "javascript"))
		} catch (e: IllegalArgumentException) {
			throw McpToolError("javascript ${e.message}")
		}
	}

	/** Null if neither is given. */
	private fun rowsArg(args: JSONObject): LongRange? {
		if (args.isNull("min_rows") && args.isNull("max_rows")) return null
		val min = intArg(args, "min_rows", 0, 0, Long.MAX_VALUE)
		val max = intArg(args, "max_rows", Long.MAX_VALUE, 0, Long.MAX_VALUE)
		if (min > max) throw McpToolError("min_rows must not be more than max_rows.")
		return min..max
	}

	private fun verbsArg(args: JSONObject): Set<TableVerb>? {
		if (args.isNull("table_verbs")) return null
		val names = args.optJSONArray("table_verbs") ?: throw McpToolError("table_verbs must be an array.")
		if (names.length() == 0) throw McpToolError("table_verbs is empty; leave it out for every verb.")
		return (0 until names.length()).mapTo(mutableSetOf()) {
			VERBS[names.opt(it)] ?: throw McpToolError("There is no verb ${names.opt(it)}; use ${VERBS.keys.joinToString()}.")
		}
	}
}
