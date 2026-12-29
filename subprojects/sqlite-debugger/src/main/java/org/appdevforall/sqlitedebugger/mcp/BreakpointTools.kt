package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.StrandedCountdown
import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.engine.BreakpointsUnavailableException
import org.appdevforall.sqlitedebugger.engine.PausedStatement
import org.appdevforall.sqlitedebugger.engine.StatementBreakpoints
import org.appdevforall.sqlitedebugger.engine.StatementError
import org.appdevforall.sqlitedebugger.engine.TableAccess
import org.appdevforall.sqlitedebugger.engine.TableCondition
import org.appdevforall.sqlitedebugger.engine.TableConditionCheck
import org.appdevforall.sqlitedebugger.engine.TableVerb
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.regex.PatternSyntaxException

/**
 * The tools for breakpoints on SQL statements (ADFA-7872). None runs SQL or takes [DatabaseTools]'s lock: a
 * query can be waiting there for a lock that only a paused statement can release.
 */
class BreakpointTools(
	private val breakpoints: StatementBreakpoints,
	private val tableCheck: TableConditionCheck,
	private val clock: () -> Long = System::currentTimeMillis,
	/** One line per tool call: its name and outcome. Never given SQL or arguments. */
	private val log: (String) -> Unit = {},
) {
	companion object {
		const val MAX_AUTO_RESUME_SECONDS = 3600L

		/** The most bound values listed for one paused statement; SQLite allows 32766. */
		const val MAX_ARGS = 1000

		/** The longest text for an error, in characters. */
		const val MAX_MESSAGE = 1000

		private val VERBS = TableVerb.entries.associateBy { it.name.lowercase(Locale.ROOT) }

		private val ERRORS = StatementError.entries.associateBy { it.name.lowercase(Locale.ROOT) }
	}

	fun tools(): List<McpTool> =
		listOf(
			tool(
				"set_breakpoint",
				"Set an SQL breakpoint",
				"Pauses the app at each SQL statement that meets every condition given (sql_pattern, table_pattern, column_pattern, " +
					"table_verbs; at least one), before the statement runs, until " +
					"resume_statement or fail_statement. The app's thread waits: on the main thread the screen freezes, and Android can " +
					"end the app unless it is chosen under Select debug app in the phone's Developer options. While a statement waits, " +
					"other statements that need its connection wait too, and one paused inside a transaction keeps the " +
					"database locked. list_breakpoints shows what is paused. If Code on the Go closes while a statement waits " +
					"without auto_resume_seconds, the app shows a ${StrandedCountdown.SECONDS} second countdown, then crashes on purpose " +
					"unless Code on the Go is back. While Code on the Go is closed and no statement waits, none pauses. " +
					"A column that table_pattern's table does not have is refused. warning in the result says that no table or column " +
					"matches yet, and can name a similar one.",
				JSONObject()
					.put("type", "object")
					.put("additionalProperties", false)
					.put(
						"properties",
						JSONObject()
							.put(
								"sql_pattern",
								prop(
									"string",
									"A regular expression, found anywhere in the statement's text as the app wrote it, with ? marks, " +
										"ignoring case. Transactions run as BEGIN EXCLUSIVE;, BEGIN IMMEDIATE;, COMMIT; or ROLLBACK;. " +
										"Examples: order by, or ^\\s*(insert|update|delete)\\b.",
								),
							).put(
								"table_pattern",
								prop(
									"string",
									"A regular expression that must match the whole name of a table the statement uses, ignoring case: " +
										"user, or user.* for every table that starts with user. Tables used in a subquery, a view or a " +
										"trigger count too.",
								),
							).put(
								"column_pattern",
								prop(
									"string",
									"A regular expression that must match the whole name of a column that the statement reads or updates " +
										"in that table, ignoring case. SELECT * reads every column. Reading a view reads each column " +
										"in its definition. INSERT and DELETE concern whole rows and have no column.",
								),
							).put(
								"table_verbs",
								JSONObject()
									.put("type", "array")
									.put("items", JSONObject().put("type", "string").put("enum", JSONArray(VERBS.keys)))
									.put(
										"description",
										"Pause only if the statement does one of these to the table: read is a SELECT at any " +
											"depth, such as one inside an INSERT, or the rows an UPDATE or DELETE looks up; " +
											"replacing a row is insert. " +
											"Without table_pattern: to any table. Default: all, or read and update with column_pattern.",
									),
							).put(
								"auto_resume_seconds",
								prop(
									"integer",
									"Resume by itself after this many seconds (1 to $MAX_AUTO_RESUME_SECONDS). Default: never.",
								),
							).put(
								"include_library_databases",
								prop("boolean", "Also pause in a library's databases, such as WorkManager's. Default false."),
							),
					),
			) { setBreakpoint(it) },
			tool(
				"list_breakpoints",
				"List SQL breakpoints",
				"Lists the SQL breakpoints and the statements paused now, oldest first, each with its database, sql, bound args, " +
					"matched_table (what met the breakpoint's table conditions; column only with column_pattern; within is " +
					"the view, trigger or WITH name that uses it), " +
					"thread, main_thread (true: the app's screen is frozen) and paused_ms. Text is cut at " +
					"${DatabaseTools.MAX_TEXT_BYTES} characters and a BLOB at ${DatabaseTools.MAX_BLOB_BYTES} bytes: sql_truncated and " +
					"cut_args (indexes into args) say so. arg_count is the number of bound values; args lists the first $MAX_ARGS.",
				readOnly = true,
			) { listBreakpoints() },
			tool(
				"remove_breakpoint",
				"Remove an SQL breakpoint",
				"Removes a breakpoint. A statement it has already paused stays paused until resume_statement.",
				idSchema("The breakpoint's id, from set_breakpoint or list_breakpoints."),
			) { removeBreakpoint(it) },
			tool(
				"resume_statement",
				"Resume a paused statement",
				"Lets a paused statement run as the app wrote it. Without id, resumes every paused statement. The breakpoint stays, " +
					"so the next statement that matches pauses again.",
				idSchema("The paused statement's id, from list_breakpoints. Default: all of them.", required = false),
			) { resumeStatement(it) },
			tool(
				"fail_statement",
				"Make a paused statement fail",
				"Ends a statement's pause with an error: the statement does not run, and the app gets the exception Android throws " +
					"for that SQLite error, with the app's own stack trace. An app that does not catch it crashes; " +
					"SQLiteDatabase.insert() and replace() catch it themselves and return -1. An open " +
					"transaction stays open, except that full, ioerr and nomem roll it back, as in SQLite: the app loses its changes " +
					"so far, and what it writes next is saved at once. A COMMIT; that fails rolls back too, with any error. " +
					"A ROLLBACK; still rolls back. The breakpoint stays, so a retry pauses again.",
				failSchema(),
				destructive = true,
			) { failStatement(it) },
		)

	private fun failSchema() =
		JSONObject()
			.put("type", "object")
			.put("additionalProperties", false)
			.put(
				"properties",
				JSONObject()
					.put("id", prop("integer", "The paused statement's id, from list_breakpoints."))
					.put(
						"error",
						prop(
							"string",
							"SQLite's name for the error, without SQLITE_. Corruption is not offered, as Android " +
								"answers it by deleting the database.",
						).put("enum", JSONArray(ERRORS.keys)),
					).put(
						"message",
						prop(
							"string",
							"The error's text, such as UNIQUE constraint failed: t.a. The code is added to it. " +
								"Default: SQLite's text for the error, without a table or column.",
						),
					),
			).put("required", JSONArray(listOf("id", "error")))

	private fun idSchema(
		description: String,
		required: Boolean = true,
	) = JSONObject()
		.put("type", "object")
		.put("additionalProperties", false)
		.put("properties", JSONObject().put("id", prop("integer", description)))
		.put("required", JSONArray(if (required) listOf("id") else emptyList<String>()))

	private fun tool(
		name: String,
		title: String,
		description: String,
		inputSchema: JSONObject = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
		readOnly: Boolean = false,
		destructive: Boolean = false,
		run: (JSONObject) -> JSONObject,
	) = McpTool(name, title, description, inputSchema, readOnly = readOnly, destructive = destructive, run = { args, _, _ ->
		var outcome = "error"
		try {
			run(args).also { outcome = "ok" }
		} finally {
			log("$name: $outcome")
		}
	})

	private fun setBreakpoint(args: JSONObject): JSONObject {
		val sql = patternArg(args, "sql_pattern")
		val tableName = patternArg(args, "table_pattern")
		val column = patternArg(args, "column_pattern")
		val verbs = verbsArg(args)
		if (sql == null && tableName == null && column == null && verbs == null) {
			throw McpToolError("Give a sql_pattern, table_pattern, column_pattern or table_verbs; sql_pattern .* matches everything.")
		}
		if (column != null && verbs != null && !TableCondition.COLUMN_VERBS.containsAll(verbs)) {
			throw McpToolError("column_pattern works only with the verbs read and update: the others concern whole rows or the table.")
		}
		val allVerbs = if (column == null) TableVerb.entries.toSet() else TableCondition.COLUMN_VERBS
		val table =
			if (tableName == null && column == null && verbs == null) null else TableCondition(tableName, verbs ?: allVerbs, column)
		// 0, below the least allowed, stands for none given.
		val seconds = intArg(args, "auto_resume_seconds", 0, 1, MAX_AUTO_RESUME_SECONDS)
		val includeLibraries = booleanArg(args, "include_library_databases")
		val names = table?.let { tableCheck.check(it, includeLibraries) }
		names?.error?.let { throw McpToolError(it) }
		val breakpoint =
			try {
				breakpoints.add(sql, table, if (seconds == 0L) null else seconds * 1000, includeLibraries)
			} catch (e: BreakpointsUnavailableException) {
				throw McpToolError(
					"SQL breakpoints need a newer sqlite-android.aar than the one in this app. Copy app/libs/sqlite-android.aar from a " +
						"new project made from the JavaScript in SQLite template, then build and run the app again.",
				)
			}
		return encode(breakpoint).put("warning", names?.warning ?: JSONObject.NULL)
	}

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

	private fun verbsArg(args: JSONObject): Set<TableVerb>? {
		if (args.isNull("table_verbs")) return null
		val names = args.optJSONArray("table_verbs") ?: throw McpToolError("table_verbs must be an array.")
		if (names.length() == 0) throw McpToolError("table_verbs is empty; leave it out for every verb.")
		return (0 until names.length()).mapTo(mutableSetOf()) {
			VERBS[names.opt(it)] ?: throw McpToolError("There is no verb ${names.opt(it)}; use ${VERBS.keys.joinToString()}.")
		}
	}

	private fun name(verb: TableVerb) = verb.name.lowercase(Locale.ROOT)

	private fun listBreakpoints() =
		JSONObject()
			.put("breakpoints", JSONArray(breakpoints.list().map(::encode)))
			.put("paused", JSONArray(breakpoints.paused().map(::encode)))

	private fun removeBreakpoint(args: JSONObject): JSONObject {
		val id = requiredId(args)
		if (!breakpoints.remove(id)) throw McpToolError("There is no breakpoint $id; list_breakpoints lists them.")
		return JSONObject().put("removed", id)
	}

	private fun resumeStatement(args: JSONObject): JSONObject {
		if (args.isNull("id")) return JSONObject().put("resumed", breakpoints.resumeAll())
		val id = requiredId(args)
		if (!breakpoints.resume(id)) throw notPaused(id)
		return JSONObject().put("resumed", 1)
	}

	private fun failStatement(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val name = stringArg(args, "error")
		val error = ERRORS[name] ?: throw McpToolError("There is no error $name; use one of ${ERRORS.keys.joinToString()}.")
		val text = if (args.isNull("message")) error.text else stringArg(args, "message")
		if (text.length > MAX_MESSAGE) throw McpToolError("message is longer than $MAX_MESSAGE characters.")
		if (!breakpoints.fail(id) { error.exception(text) }) throw notPaused(id)
		return JSONObject().put("failed", id).put("code", error.code)
	}

	private fun notPaused(id: Long) = McpToolError("Statement $id is not paused, or was already resumed; list_breakpoints lists them.")

	private fun requiredId(args: JSONObject): Long {
		if (args.isNull("id")) throw McpToolError("id is required.")
		return intArg(args, "id", 0, 1, Long.MAX_VALUE)
	}

	private fun encode(b: Breakpoint) =
		JSONObject()
			.put("id", b.id)
			.put("sql_pattern", b.sqlPattern?.pattern ?: JSONObject.NULL)
			.put("table_pattern", b.table?.name?.pattern ?: JSONObject.NULL)
			.put("column_pattern", b.table?.column?.pattern ?: JSONObject.NULL)
			.put("table_verbs", b.table?.let { JSONArray(it.verbs.map(::name)) } ?: JSONObject.NULL)
			.put("auto_resume_seconds", b.autoResumeMs?.let { it / 1000 } ?: JSONObject.NULL)
			.put("include_library_databases", b.includeLibraryDatabases)

	private fun encode(a: TableAccess) =
		JSONObject()
			.put("table", a.table)
			.put("column", a.column ?: JSONObject.NULL)
			.put("verb", name(a.verb))
			.put("within", a.within ?: JSONObject.NULL)

	private fun encode(s: PausedStatement): JSONObject {
		val args = s.args.take(MAX_ARGS).map(::sqliteValue)
		val cut = JSONArray()
		val values =
			args.mapIndexed { i, v ->
				when {
					v is String && v.length > DatabaseTools.MAX_TEXT_BYTES -> {
						cut.put(i)
						v.take(DatabaseTools.MAX_TEXT_BYTES)
					}

					v is ByteArray && v.size > DatabaseTools.MAX_BLOB_BYTES -> {
						cut.put(i)
						DatabaseTools.encodeValue(v.copyOf(DatabaseTools.MAX_BLOB_BYTES), truncated = true)
					}

					else -> {
						DatabaseTools.encodeValue(v)
					}
				}
			}
		return JSONObject()
			.put("id", s.id)
			.put("breakpoint_id", s.breakpointId)
			.put("matched_table", s.access?.let(::encode) ?: JSONObject.NULL)
			.put("database", s.database)
			.put("sql", s.sql.take(DatabaseTools.MAX_TEXT_BYTES))
			.put("sql_truncated", s.sql.length > DatabaseTools.MAX_TEXT_BYTES)
			.put("args", JSONArray(values))
			.put("arg_count", s.args.size)
			.put("storage_classes", DatabaseTools.storageClasses(args))
			.put("cut_args", cut)
			.put("thread", s.threadName)
			.put("main_thread", s.onMainThread)
			.put("paused_ms", clock() - s.pausedAtMs)
	}

	/** The value requery binds for [arg] (`SQLiteConnection.bindArguments`): it takes any object. */
	private fun sqliteValue(arg: Any?): Any? =
		when (arg) {
			null, is ByteArray, is Long, is Double -> arg
			is Float -> arg.toDouble()
			is Int, is Short, is Byte -> (arg as Number).toLong()
			is Boolean -> if (arg) 1L else 0L
			else -> arg.toString()
		}
}
