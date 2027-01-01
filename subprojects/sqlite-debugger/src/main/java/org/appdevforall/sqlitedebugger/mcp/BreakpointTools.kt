package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.StrandedCountdown
import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.engine.BreakpointsUnavailableException
import org.appdevforall.sqlitedebugger.engine.DebugEngineException
import org.appdevforall.sqlitedebugger.engine.EarlyPragmas
import org.appdevforall.sqlitedebugger.engine.ExecuteResult
import org.appdevforall.sqlitedebugger.engine.ExpressionCheck
import org.appdevforall.sqlitedebugger.engine.JavaScript
import org.appdevforall.sqlitedebugger.engine.JavaScriptCondition
import org.appdevforall.sqlitedebugger.engine.ParameterFragments
import org.appdevforall.sqlitedebugger.engine.PausedStatement
import org.appdevforall.sqlitedebugger.engine.QueryLimits
import org.appdevforall.sqlitedebugger.engine.ResultKind
import org.appdevforall.sqlitedebugger.engine.RunningCondition
import org.appdevforall.sqlitedebugger.engine.StatementArray
import org.appdevforall.sqlitedebugger.engine.StatementArrayEditor
import org.appdevforall.sqlitedebugger.engine.StatementArrayQuery
import org.appdevforall.sqlitedebugger.engine.StatementBreakpoints
import org.appdevforall.sqlitedebugger.engine.StatementError
import org.appdevforall.sqlitedebugger.engine.StatementExpression
import org.appdevforall.sqlitedebugger.engine.StatementOutcome
import org.appdevforall.sqlitedebugger.engine.TableAccess
import org.appdevforall.sqlitedebugger.engine.TableCondition
import org.appdevforall.sqlitedebugger.engine.TableConditionCheck
import org.appdevforall.sqlitedebugger.engine.TableVerb
import org.appdevforall.sqlitedebugger.engine.TransactionResult
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The tools for breakpoints on SQL statements (ADFA-7872). None takes [DatabaseTools]'s lock: a query can be waiting there for
 * a lock that only a paused statement can release. Those that run SQL on the app's databases do it on a paused statement's connection.
 */
class BreakpointTools(
	private val breakpoints: StatementBreakpoints,
	private val tableCheck: TableConditionCheck,
	private val arrayQuery: StatementArrayQuery,
	private val arrayEditor: StatementArrayEditor,
	private val expressionCheck: ExpressionCheck,
	private val javaScript: JavaScript,
	private val clock: () -> Long = System::currentTimeMillis,
	/** One line per tool call: its name and outcome. Never given SQL or arguments. */
	private val log: (String) -> Unit = {},
) {
	private class RestoredCheck(
		/** The databases open at the time. */
		val databases: Set<String>,
		val warning: String?,
	)

	/** The last check of each saved breakpoint, by its id. */
	private val restoredChecks = ConcurrentHashMap<Long, RestoredCheck>()

	companion object {
		/** The most bound values listed for one paused statement; SQLite allows 32766. */
		const val MAX_ARGS = StatementBreakpoints.MAX_NAMED_ARGS

		private const val LOCK_WARNING =
			"This statement's transaction holds the database's write lock, so nothing else can write to that database while the " +
				"statement waits: the app's other writers wait too, and another process can get \"database is locked\". " +
				"resume_statement lets it go on (record true keeps a copy), abort_transaction rolls it back."

		private const val UNSAVED_WARNING =
			"This statement has run but is not saved yet, so that it can be undone. Until it goes on, nothing else can write to that " +
				"database: the app's other writers wait, and another process can get \"database is locked\". " +
				"resume_statement saves it, undo_statement takes back what it changed."

		/** The longest text for an error, in characters. */
		const val MAX_MESSAGE = 1000

		private val ERRORS = StatementError.entries.associateBy { it.name.lowercase(Locale.ROOT) }
	}

	fun tools(): List<McpTool> =
		listOf(
			tool(
				"set_breakpoint",
				"Set an SQL breakpoint",
				"Pauses the app at each SQL statement that meets every condition given (sql_pattern, table_pattern, column_pattern, " +
					"table_verbs, expression, javascript, slower_than_ms, only_if_failed, min_rows, max_rows; at least one), before the " +
					"statement runs, or after it with any of the last four, or at its transaction's COMMIT with at_commit, until " +
					"resume_statement or fail_statement. The app's thread waits: on the main thread the screen freezes, " +
					"and Android can end the app unless it is chosen under Select debug app in the phone's Developer options. " +
					"While a statement waits, other statements that need its connection wait too. One paused inside a " +
					"transaction can keep the database locked: the app's other writers then wait until it goes on, " +
					"and list_breakpoints warns. " +
					"list_breakpoints shows what is paused. If Code on the Go closes while a statement waits " +
					"without auto_resume_seconds, the app shows a ${StrandedCountdown.SECONDS} second " +
					"countdown, then crashes on purpose unless Code on the Go is back. " +
					"While Code on the Go is closed and no statement waits, none pauses. " +
					"A column that table_pattern's table does not have is refused. warning in the result says that no table or column " +
					"matches yet, and can name a similar one. The breakpoint is saved in the app's private files and is there " +
					"again when the app restarts; saved false says that failed.",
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
									.put("items", JSONObject().put("type", "string").put("enum", JSONArray(BreakpointJson.VERBS.keys)))
									.put(
										"description",
										"Pause only if the statement does one of these to the table: read is a SELECT at any " +
											"depth, such as one inside an INSERT, or the rows an UPDATE or DELETE looks up; " +
											"replacing a row is insert. " +
											"Without table_pattern: to any table. Default: all, or read and update with column_pattern.",
									),
							).put(
								"expression",
								prop(
									"string",
									"An SQL expression that must be true for the values the statement binds: :price > 100 AND " +
										"length(:name) < 3. :price is the first value that is stored in or compared with a column named " +
										"price, with that column's type; ?1 is the first value, ?2 the second. " +
										"arg_columns in list_breakpoints shows both. query() and rawQuery() bind numbers as text, " +
										"so write CAST(?1 AS REAL) > 100. A statement without such a value does not pause, " +
										"nor does one with the value written in its text. SQLite's functions " +
										"work, such as abs, lower, sqrt, sin and strftime, and those that the app registers on its " +
										"connection. No tables or subqueries. Example that pauses about every tenth statement: " +
										"random() % 10 = 0. It is evaluated before the statement runs, with the app's own values, " +
										"also with slower_than_ms and the like. expression_error in list_breakpoints says if it " +
										"failed for a statement, which then did not pause. condition_timeout_ms limits its time.",
								),
							).put(
								"javascript",
								prop(
									"string",
									"A JavaScript expression that must be true for the same values, for what is awkward in SQL: " +
										"values.price > 100 && /^a/.test(args[1]). values.price is :price of expression, and args[0] is " +
										"its ?1: args counts from 0. NULL is null, a blob a Uint8Array, and an integer over 2^53 a " +
										"BigInt. If it asks for a value the statement does not have, the statement does not pause; " +
										"'price' in values tells. Also: statement.sql, .database, .thread, .mainThread, " +
										".transaction {open, writes} and .tables [{verb, table, column}]. stack(): the calls that led " +
										"to the statement, innermost first, [{class, method, file, line}]. db.query(sql, ...values): " +
										"rows as objects, read-only, on the app's connection, so with unsaved changes and the app's " +
										"SQL functions. log(...values): returns true; script_log in list_breakpoints has it. " +
										"file.read, readBytes, write, append, exists and list take a path, from the app's files " +
										"directory unless it begins with /. http.get(url, {headers, timeoutMs}) and " +
										"http.post(url, body, {...}): {status, headers, text}; 10 s unless timeoutMs is given, and no " +
										"longer than condition_timeout_ms, so raise that. Nothing is asynchronous. " +
										"What it puts in globalThis stays until the app restarts or a script is stopped. For " +
										"several statements: (() => { ...; return x; })(). condition_timeout_ms limits its time.",
								),
							).put(
								"condition_timeout_ms",
								prop(
									"integer",
									"How many milliseconds expression and javascript may each take for a statement, up to " +
										"${BreakpointJson.MAX_CONDITION_LIMIT_MS}; 0: no limit, as for an app function that waits " +
										"for the user. The app's thread waits meanwhile, so an app function that uses the network " +
										"should set a connect and a read timeout. One that takes longer is stopped, the statement " +
										"runs without a pause, and the breakpoint is turned off: the app shows that, and " +
										"off_reason has it. Turning the breakpoint off or removing it stops its condition too. Some " +
										"functions cannot be stopped, such as one in C. Default ${Breakpoint.DEFAULT_CONDITION_LIMIT_MS}.",
								),
							).put(
								"slower_than_ms",
								prop(
									"integer",
									"Pause only a statement that took longer than this many milliseconds (1 to " +
										"${BreakpointJson.MAX_SLOWER_THAN_MS}), and only after it has run, before the app gets the " +
										"result; outcome in list_breakpoints has ran_ms. can_undo there says whether what " +
										"it changed can be undone: " +
										"only in a transaction. For a query it " +
										"is the time to count its rows. Waiting for a lock counts, except while a " +
										"statement the debugger has paused holds one, in any database. Default: pause before the statement runs, whatever it takes.",
								),
							).put(
								"only_if_failed",
								prop(
									"boolean",
									"Pause only a statement that failed, and only after that, before the app gets the exception; outcome " +
										"in list_breakpoints has the error. This also finds errors the app hides: insert() catches them " +
										"and returns -1. A statement SQLite cannot compile, as when a table is missing, pauses too, " +
										"without its args, but not with table_pattern, column_pattern or table_verbs, as its tables are " +
										"not known. With slower_than_ms the statement must have run and taken longer too. Default false.",
								),
							).put(
								"min_rows",
								prop(
									"integer",
									"Pause only a statement that inserted, updated or deleted at least this many rows, or a query that " +
										"has at least as many, and only after it has run, before the app gets the result; outcome in " +
										"list_breakpoints has the number. What it changed can still be undone if can_undo " +
										"there is true. Rows that triggers and " +
										"foreign keys change do not count. A query is counted when the app first uses its cursor. Not " +
										"counted, so never paused: a query for a single value, as DatabaseUtils.queryNumEntries, and " +
										"statements such as CREATE TABLE, except through rawQuery, where they have 0. " +
										"Not with only_if_failed. Default: no lower limit.",
								),
							).put(
								"max_rows",
								prop(
									"integer",
									"The same for at most this many rows: 0 finds a query without a result and an UPDATE that changed " +
										"nothing. With min_rows, both must be true. Default: no upper limit.",
								),
							).put(
								"at_commit",
								prop(
									"boolean",
									"Let the statements that meet the conditions run, and pause once, at the COMMIT of " +
										"their transaction: for an app " +
										"that stores rows in its own loop. query_transaction then shows the rows and " +
										"edit_transaction changes " +
										"them before they are saved. matched_table is that of the first such statement. " +
										"Only for transactions " +
										"begun with beginTransaction() or BEGIN after the breakpoint was set; one that " +
										"is rolled back does not pause, nor " +
										"does a statement outside a transaction. Not with slower_than_ms, only_if_failed, min_rows, " +
										"max_rows or if_write_locked record. Default false.",
								),
							).put(
								"auto_resume_seconds",
								prop(
									"integer",
									"Resume by itself after this many seconds (1 to ${BreakpointJson.MAX_AUTO_RESUME_SECONDS}). Default: never.",
								),
							).put(
								"include_library_databases",
								prop("boolean", "Also pause in a library's databases, such as WorkManager's. Default false."),
							).put(
								"if_write_locked",
								prop(
									"string",
									"What to do with a statement whose transaction already holds the database's write lock, as every one " +
										"after beginTransaction() does. pause (default), or record: it runs without a pause, so nothing " +
										"waits for the lock, and get_recorded_statements lists it.",
								).put("enum", JSONArray(listOf(BreakpointJson.PAUSE, BreakpointJson.RECORD))),
							),
					),
			) { setBreakpoint(it) },
			tool(
				"list_breakpoints",
				"List SQL breakpoints",
				"Lists the SQL breakpoints, on or off, and the statements paused now. off_reason says why the debugger turned a saved " +
					"breakpoint off, as when its column is gone, or one whose expression or " +
					"javascript did not end; enable_breakpoint turns it on. " +
					"expression_error, if not null, is why a breakpoint's expression or javascript could not be " +
					"evaluated for a statement, which then did not pause (the last such). condition_running, if not null, is a condition " +
					"that runs now while the app waits for it: for how long (ms), on which thread, and at which line of the app's. " +
					"script_log has the last lines that its javascript wrote with log(). " +
					"Paused statements are listed oldest first, each with its database, sql, bound args, " +
					"matched_table (what met the breakpoint's table conditions; column only with column_pattern; within is " +
					"the view, trigger or WITH name that uses it), " +
					"thread, main_thread (true: the app's screen is frozen), paused_ms, in_transaction, holds_write_lock " +
					"and lock_warning. Text is cut at " +
					"${DatabaseTools.MAX_TEXT_BYTES} characters and a BLOB at ${DatabaseTools.MAX_BLOB_BYTES} bytes: sql_truncated and " +
					"cut_args (indexes into args) say so. arg_count is the number of bound values; args lists the first $MAX_ARGS. " +
					"arg_columns has, for each of args, the table.column it is stored in or compared with, or null; arg_sql then has the " +
					"SQL around it, such as LIMIT ?, with ?2 for the second of several. edited_args (indexes into args) are the values " +
					"set_statement_args changed. array, if not null, says that this statement is part of storing an array or list: from " +
					"(Room, or the bulkInsert or applyBatch of a content provider of the app's), size, index of the item being stored " +
					"(from 0; null if not known), columns, and rows, how many of its items " +
					"query_statement_array shows, up to ${StatementArray.MAX_ROWS} and about " +
					"${StatementArray.MAX_BYTES / (1024 * 1024)} MiB. If editable is true, edit_statement_array can change the items not " +
					"stored yet; edited says that it has. From Room, an index of null then means that no item is left, so " +
					"that the statement does not run. " +
					"outcome is null until the statement has run or failed; after resume_statement with " +
					"stop_after, or at a breakpoint with slower_than_ms, only_if_failed, min_rows or max_rows, it has ran_ms, " +
					"error (the exception the app is about to get, or null) " +
					"changed_rows if it is an INSERT, UPDATE or DELETE that worked, " +
					"and, if the app asked for it, one of inserted_row_id (-1: none), " +
					"rows (how many a query has; not when its cursor goes back to its " +
					"start) or value (what a query for one number returned). " +
					"can_undo true: the statement has changed the database, or its schema, and undo_statement or " +
					"fail_statement can still " +
					"undo that. No other connection, so neither query nor execute, sees the change until the statement goes on. " +
					"sqlite_messages: what SQLite wrote to the app's log as it compiled and ran the statement, the last few lines, " +
					"each with its result code; \"(284) automatic index on t(a)\" means that t lacks an index on a. SQLite compiles a " +
					"statement only once while requery keeps it, so later runs do not repeat those. " +
					"pragma_warning, if not null, says that a paused PRAGMA has already changed its setting.",
				readOnly = true,
			) { listBreakpoints() },
			tool(
				"enable_breakpoint",
				"Turn an SQL breakpoint on or off",
				"Turns a breakpoint on, or off with enabled false. One that is off pauses nothing, and stays in the list and saved. " +
					"Turning it on checks its names again, as set_breakpoint does. A statement it has already paused stays paused.",
				JSONObject()
					.put("type", "object")
					.put("additionalProperties", false)
					.put(
						"properties",
						JSONObject()
							.put("id", prop("integer", "The breakpoint's id, from set_breakpoint or list_breakpoints."))
							.put("enabled", prop("boolean", "false turns it off. Default true.")),
					).put("required", JSONArray(listOf("id"))),
			) { enableBreakpoint(it) },
			tool(
				"remove_breakpoint",
				"Remove an SQL breakpoint",
				"Removes a breakpoint, also from those saved. A statement it has already paused stays paused until resume_statement.",
				idSchema("The breakpoint's id, from set_breakpoint or list_breakpoints."),
			) { removeBreakpoint(it) },
			tool(
				"explain_statement",
				"Explain a paused statement",
				"Returns how SQLite parsed a paused statement and how it will run it; the statement stays paused. " +
					"plan is its query plan, as explain_query_plan returns it: SCAN reads a whole table, SEARCH uses an index or the " +
					"rowid. It is empty if there is nothing to choose, as for INSERT ... VALUES. " +
					"tree is SQLite's parse tree as text: how AND, OR and NOT group and what each clause holds. VARIABLE(?,2) is the " +
					"second bound value, index 1 in args. Unlike explain_query_plan, this works while the statement keeps the " +
					"database locked, and with temporary tables and the app's own SQL functions. " +
					"error, if not null, is why SQLite cannot compile the statement, which the app gets when it resumes " +
					"unless the statement has already run, or why the tree " +
					"or the plan is missing. Only SELECT, INSERT, UPDATE, DELETE and CREATE TABLE ... AS can be explained.",
				idSchema("The paused statement's id, from list_breakpoints."),
				readOnly = true,
			) { explainStatement(it) },
			tool(
				"query_statement_array",
				"Query the array a paused statement is part of",
				"Lists or searches the items of the array that the app is storing with one call, where a paused " +
					"statement stores one of them: list_breakpoints then shows array. The app runs a statement for each item, in " +
					"order: the items before array.index have run already. sql is one SELECT on the table " +
					"${StatementArrayQuery.TABLE}, which has a row for each item: ${StatementArrayQuery.INDEX}, its place from 0, " +
					"then array.columns. If array.from is Room, those are the values its statement binds, and edits show, except one " +
					"that set_statement_args made at an earlier item. For bulkInsert they are the keys of the ContentValues, for " +
					"applyBatch operation (insert, update, delete, assert or call), uri and then those keys; NULL can mean that the item " +
					"lacks the key, <result of 0> stands for what operation 0 returns, and set_statement_args does not show. " +
					"Example: SELECT * FROM ${StatementArrayQuery.TABLE} WHERE price > 10. " +
					"The table is in a temporary in-memory database, without the app's tables, column types or collations, so " +
					"text compares by case. Works while the database is locked. " +
					"items_left_out is how many items the table lacks: null ones, those that could not be read and those past the " +
					"limits of array.rows. " +
					"The rest is as in the result of query: at most max_rows rows. " +
					"${DatabaseTools.PAGING_NOTE} ${DatabaseTools.VALUES_NOTE} " +
					"TEXT cells are cut at ${DatabaseTools.MAX_TEXT_BYTES} bytes and BLOBs at ${DatabaseTools.MAX_BLOB_BYTES}: " +
					DatabaseTools.CUT_CELLS_NOTE,
				arraySchema(),
				readOnly = true,
			) { args, deadline, cancel -> queryArray(args, deadline, cancel) },
			tool(
				"edit_statement_array",
				"Edit the array a paused statement is part of",
				"Changes, adds, removes, copies or reorders the items that the app has not stored yet, the paused statement's own " +
					"included unless it has run or array.from is not Room, if array.editable is true in list_breakpoints; the " +
					"statement stays paused. sql is " +
					"one INSERT, UPDATE or DELETE on the table ${StatementArrayQuery.TABLE}, which has the columns that " +
					"query_statement_array shows but only those items. Afterwards the app stores its rows sorted by " +
					"${StatementArrayQuery.INDEX}, which can be any number, such as 2.5 to put a row between items 2 and 3; rows with " +
					"the same one stay in order, new ones last, and those without one go to the end. Then they are numbered again. " +
					"Examples: UPDATE array SET price = NULL WHERE price > 10; DELETE FROM array WHERE name LIKE 'a%'; " +
					"INSERT INTO array SELECT * FROM array WHERE id = 5 (a copy); " +
					"UPDATE array SET array_index = -array_index (the reverse order). " +
					"The paused statement takes the values of the row that is now first, or does not run if none is left. " +
					"All rows are stored one after the other when it resumes, each pausing at a breakpoint it meets. " +
					"The app's own objects do not change. It gets the new row IDs and counts of its own items: -1 and 0 for a deleted " +
					"one, and nothing of an added one. If a row fails, the app gets the error, as for its own items, and the rest are " +
					"not stored. Later calls add to earlier ones. Not for @Upsert, which chooses for each item between two " +
					"statements: use set_statement_args at each. " +
					"If array.from is bulkInsert or applyBatch, the content provider has the item at array.index already, so the table " +
					"lacks it and the paused statement does not change: use set_statement_args. NULL in an added row leaves the key out. " +
					"A provider with its own loop stores as many items as before, so they can only be changed and reordered; of " +
					"applyBatch only the values of insert and update rows can change. " +
					"The result is the statement as list_breakpoints lists it, with changed_items, how many rows sql changed.",
				arrayEditSchema(),
				readOnly = false,
				destructive = true,
			) { args, deadline, _ -> editArray(args, deadline) },
			tool(
				"query_transaction",
				"Query a paused transaction",
				"Runs one query on the connection of a paused statement, which stays paused. Unlike query, it sees what the " +
					"open transaction has changed and not saved yet, temporary tables and the app's own SQL functions, and works while " +
					"the transaction keeps the database locked. The table changed_rows lists what the transaction has changed, in order: " +
					"table_name, row_id and change (insert, update or delete), triggers included. Example: SELECT * FROM item WHERE " +
					"rowid IN (SELECT row_id FROM changed_rows WHERE table_name = 'item'). It lacks tables made WITHOUT ROWID, rows that " +
					"a REPLACE or a DELETE without a WHERE removed, and changes past the first 100000 " +
					"(changed_rows_left_out counts those); a " +
					"change that was undone stays in it. It is there only in a transaction begun with " +
					"beginTransaction() or BEGIN while a breakpoint with at_commit was on. " +
					"The rest is as in the result of query: at most max_rows rows. ${DatabaseTools.PAGING_NOTE} " +
					"${DatabaseTools.VALUES_NOTE} " +
					"TEXT cells are cut at ${DatabaseTools.MAX_TEXT_BYTES} bytes and BLOBs at ${DatabaseTools.MAX_BLOB_BYTES}: " +
					DatabaseTools.CUT_CELLS_NOTE,
				transactionSchema("The query. Default: SELECT * FROM changed_rows.", required = false, offset = true),
				readOnly = true,
			) { args, deadline, cancel -> queryTransaction(args, deadline, cancel) },
			tool(
				"edit_transaction",
				"Edit a paused transaction",
				"Runs one INSERT, UPDATE, DELETE or REPLACE on the real tables inside the open transaction of a paused statement, " +
					"which stays paused. The change is saved if the app commits, and lost if the transaction is rolled back. " +
					"To change the rows an app stored in its own loop, pause at the end with a breakpoint with at_commit. " +
					"Triggers and constraints apply. The app is not told, and its objects do not change. Works " +
					"also in a Room database. An sql that fails changes nothing, but some errors, such as a full disk, INSERT OR " +
					"ROLLBACK or the time limit, make SQLite roll back the whole transaction: the error then has " +
					"transaction_lost true, and the paused statement " +
					"and the later ones of its transaction fail as after abort_transaction. If the statement stopped after " +
					"it ran, undo_statement takes back this change too. " +
					"The result has changes, last_insert_rowid and, with RETURNING, the rows as in the result of " +
					"execute. Outside a transaction use execute.",
				transactionSchema("The statement.", required = true, offset = false),
				readOnly = false,
				destructive = true,
			) { args, deadline, cancel -> editTransaction(args, deadline, cancel) },
			tool(
				"set_statement_args",
				"Change a paused statement's values",
				"Changes bound values of a paused statement, which it runs with when it resumes; it stays paused. Only this run " +
					"changes: the app's own variables do not, and the app is not told. A query uses the new values for all of its " +
					"rows, also if its cursor is read again. A value keeps the type given here, so \"5\" is TEXT and 5 INTEGER; " +
					"storage_classes in list_breakpoints has the present ones. Later calls add to earlier ones. " +
					"The result is the statement as list_breakpoints lists it.",
				editSchema(),
				destructive = true,
			) { setStatementArgs(it) },
			tool(
				"resume_statement",
				"Resume a paused statement",
				"Lets a paused statement run, with the values from set_statement_args if any. With stop_after it pauses again " +
					"once it has run, before the app gets the result: list_breakpoints then shows it with the same id and its " +
					"outcome, and resume_statement gives the app that outcome, fail_statement an error in its place. " +
					"What a statement changed outside a transaction, while can_undo is true, is saved only when it resumes; if that " +
					"fails, as for a deferred foreign key, the app gets the error. " +
					"Without id, resumes every paused statement. The breakpoint stays, so the next statement that matches pauses again.",
				resumeSchema(),
			) { resumeStatement(it) },
			tool(
				"undo_statement",
				"Undo what a paused statement changed",
				"For a statement that stopped after it ran, with can_undo true in list_breakpoints: takes back what this one statement " +
					"changed, with its triggers, not the rest of its transaction, and resumes it. The app still gets the outcome, so " +
					"it believes the change was made; fail_statement undoes it and gives the app an error. " +
					"To have a statement stop there, use resume_statement with stop_after, or a breakpoint with min_rows or max_rows, " +
					"or in a transaction slower_than_ms.",
				undoSchema(),
				destructive = true,
			) { undoStatement(it) },
			tool(
				"fail_statement",
				"Make a paused statement fail",
				"Ends a statement's pause with an error: the statement does not run (but some PRAGMAs already have: see " +
					"pragma_warning in list_breakpoints), and the app gets the exception Android throws " +
					"for that SQLite error, with the app's own stack trace. An app that does not catch it crashes; " +
					"SQLiteDatabase.insert() and replace() catch it themselves and return -1. An open " +
					"transaction stays open, except that full, ioerr and nomem roll it back, as in SQLite: the app loses its changes " +
					"so far, and what it writes next is saved at once. A COMMIT; that fails rolls back too, with any error. " +
					"A ROLLBACK; still rolls back. The breakpoint stays, so a retry pauses again. " +
					"For a statement that stopped after it ran (outcome in list_breakpoints), what it changed is undone if can_undo is " +
					"true, as SQLite does for a statement that fails, unless undo is false. Else the change stays, in the open " +
					"transaction or, outside one, saved; abort_transaction undoes it in a transaction. After a BEGIN; the new " +
					"transaction is rolled back. After a COMMIT; the data stays saved, though " +
					"the app gets the error.",
				failSchema(),
				destructive = true,
			) { failStatement(it) },
			tool(
				"abort_transaction",
				"Abort a paused statement's transaction",
				"For a statement paused inside a transaction: rolls the transaction back at once, which frees the database's lock. The " +
					"app loses the transaction's changes so far, also those of a statement that stopped after it ran. One that has not " +
					"run does not. It and every later statement of that " +
					"transaction, a commit too, fail with SQLiteAbortException, so an app that carries on saves nothing " +
					"of it. That ends when the app ends the transaction. An app that does not catch the exception crashes. Outside a " +
					"transaction, use fail_statement.",
				idSchema("The paused statement's id, from list_breakpoints."),
				destructive = true,
			) { abortTransaction(it) },
			tool(
				"get_recorded_statements",
				"List recorded statements",
				"Lists the statements that ran without a pause because of if_write_locked record, or that " +
					"resume_statement resumed with record true: oldest first, " +
					"the latest ${StatementBreakpoints.MAX_RECORDED} since the app started. dropped counts older ones. " +
					"Each has the fields of a paused statement in list_breakpoints, with ms_ago " +
					"in place of paused_ms, and at most " +
					"${PausedStatement.MAX_RECORDED_CHARS} characters and bytes of its values together. outcome is there only for " +
					"one recorded after it ran; undone says that undo_statement then took back what it changed.",
				JSONObject()
					.put("type", "object")
					.put("additionalProperties", false)
					.put("properties", JSONObject().put("clear", prop("boolean", "Empty the record after reading it. Default false."))),
			) { recordedStatements(it) },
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
					).put(
						"undo",
						prop(
							"boolean",
							"For a statement that has run: also take back what it changed. Default: true if can_undo is.",
						),
					),
			).put("required", JSONArray(listOf("id", "error")))

	private fun editSchema() =
		JSONObject()
			.put("type", "object")
			.put("additionalProperties", false)
			.put(
				"properties",
				JSONObject()
					.put("id", prop("integer", "The paused statement's id, from list_breakpoints."))
					.put(
						"edits",
						JSONObject()
							.put("type", "array")
							.put("description", "The values to change. May be left out with reset.")
							.put(
								"items",
								JSONObject()
									.put("type", "object")
									.put("additionalProperties", false)
									.put(
										"properties",
										JSONObject()
											.put("index", prop("integer", "The value's index in args, from 0."))
											.put(
												"value",
												JSONObject()
													.put("type", JSONArray(listOf("string", "number", "null")))
													.put("description", "The new value; null for NULL."),
											).put("hex", prop("string", "In place of value: a BLOB's bytes as hex digits, such as 00ff.")),
									).put("required", JSONArray(listOf("index"))),
							),
					).put("reset", prop("boolean", "First put the app's own values, and its array's items, back. Default false.")),
			).put("required", JSONArray(listOf("id")))

	private fun resumeSchema(): JSONObject {
		val schema = idSchema("The paused statement's id, from list_breakpoints. Default: all of them.", required = false)
		schema
			.getJSONObject("properties")
			.put("record", prop("boolean", "Also keep a copy for get_recorded_statements. Default false."))
			.put("stop_after", prop("boolean", "Pause again when the statement has run. Needs id. Default false."))
		return schema
	}

	private fun undoSchema(): JSONObject {
		val schema = idSchema("The paused statement's id, from list_breakpoints.")
		schema.getJSONObject("properties").put("record", prop("boolean", "Also keep a copy for get_recorded_statements. Default false."))
		return schema
	}

	private fun arraySchema(): JSONObject {
		val schema = idSchema("The paused statement's id, from list_breakpoints.")
		schema
			.getJSONObject("properties")
			.put("sql", prop("string", "The query. Default: SELECT * FROM ${StatementArrayQuery.TABLE}."))
			.put("offset", prop("integer", "Rows to skip. Default 0."))
			.put(
				"max_rows",
				prop("integer", "Rows to return. Default ${DatabaseTools.DEFAULT_MAX_ROWS}, at most ${DatabaseTools.MAX_ROWS}."),
			)
		return schema
	}

	private fun arrayEditSchema(): JSONObject {
		val schema = idSchema("The paused statement's id, from list_breakpoints.")
		schema
			.getJSONObject("properties")
			.put("sql", prop("string", "The statement that edits the table. May be left out with reset."))
			.put(
				"reset",
				prop(
					"boolean",
					"First put the items, and the statement's values, back as they were when it paused, also if sql then fails. Default false.",
				),
			)
		return schema
	}

	private fun transactionSchema(
		sql: String,
		required: Boolean,
		offset: Boolean,
	): JSONObject {
		val schema = idSchema("The paused statement's id, from list_breakpoints.")
		val properties =
			schema
				.getJSONObject("properties")
				.put("sql", prop("string", sql))
				.put(
					"args",
					JSONObject()
						.put("type", JSONArray(listOf("array", "object")))
						.put("description", "Values to bind: an array for ?, or an object of names and values for :name. As in query."),
				).put(
					"max_rows",
					prop("integer", "Rows to return. Default ${DatabaseTools.DEFAULT_MAX_ROWS}, at most ${DatabaseTools.MAX_ROWS}."),
				)
		if (offset) properties.put("offset", prop("integer", "Rows to skip. Default 0."))
		if (required) schema.put("required", JSONArray(listOf("id", "sql")))
		return schema
	}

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
	) = tool(name, title, description, inputSchema, readOnly, destructive) { args, _, _ -> run(args) }

	private fun tool(
		name: String,
		title: String,
		description: String,
		inputSchema: JSONObject,
		readOnly: Boolean,
		destructive: Boolean = false,
		run: (args: JSONObject, deadlineMs: Long?, cancel: McpCancel) -> JSONObject,
	) = McpTool(name, title, description, inputSchema, readOnly = readOnly, destructive = destructive, run = { args, deadline, cancel ->
		breakpoints.clientSeen()
		var outcome = "error"
		try {
			run(args, deadline, cancel).also { outcome = "ok" }
		} finally {
			log("$name: $outcome")
		}
	})

	private fun setBreakpoint(args: JSONObject): JSONObject {
		val condition = BreakpointJson.condition(args)
		val warning = check(condition.table, condition.expression, condition.javaScript, condition.includeLibraryDatabases)
		val breakpoint =
			hooked {
				breakpoints.add(
					condition.sql,
					condition.table,
					condition.autoResumeMs,
					condition.includeLibraryDatabases,
					condition.recordIfWriteLocked,
					condition.slowerThanMs,
					condition.onlyIfFailed,
					condition.rows,
					condition.atCommit,
					condition.expression,
					condition.javaScript,
					condition.conditionLimitMs,
				)
			}
		return changed(breakpoint, warning)
	}

	private fun enableBreakpoint(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val enabled = args.isNull("enabled") || booleanArg(args, "enabled")
		val breakpoint = breakpoints.list().find { it.id == id } ?: throw noBreakpoint(id)
		val warning =
			if (enabled) {
				check(breakpoint.table, breakpoint.expression, breakpoint.javaScript, breakpoint.includeLibraryDatabases)
			} else {
				null
			}
		return changed(hooked { breakpoints.setEnabled(id, enabled) } ?: throw noBreakpoint(id), warning)
	}

	/** Returns a warning, or null. */
	private fun check(
		table: TableCondition?,
		expression: StatementExpression?,
		condition: JavaScriptCondition?,
		includeLibraryDatabases: Boolean,
	): String? {
		condition?.let { c ->
			javaScript.check(c.text)?.let { throw McpToolError("javascript cannot be used: ${whatIsWrong(c.text, it)}") }
		}
		val result = expression?.let(expressionCheck::check)
		result?.error?.let { throw McpToolError(it) }
		val warnings = mutableListOf(checkNames(table, includeLibraryDatabases), result?.warning)
		// Only warnings, since the value can be of another table than table_pattern's.
		expression?.columns?.mapTo(warnings) { name ->
			val column = if (name.all { it.isLetterOrDigit() || it == '_' }) name else Regex.escape(name)
			val anywhere = TableCondition(null, setOf(TableVerb.READ), Regex(column, RegexOption.IGNORE_CASE))
			tableCheck.check(anywhere, includeLibraryDatabases).warning
		}
		return warnings
			.filterNotNull()
			.distinct()
			.joinToString(" ")
			.ifEmpty { null }
	}

	/** The debugger puts a script in parentheses, so for one that ends too early [error] would name one that the user did not write. */
	private fun whatIsWrong(
		script: String,
		error: String,
	) = if (")" in error && javaScript.check("$script\n0") == null) {
		"it ends too early, where a value must follow."
	} else {
		"$error. It must be one expression."
	}

	/** Returns a warning, or null. */
	private fun checkNames(
		table: TableCondition?,
		includeLibraryDatabases: Boolean,
	): String? {
		val names = table?.let { tableCheck.check(it, includeLibraryDatabases) } ?: return null
		names.error?.let { throw McpToolError(listOfNotNull(it, names.wayThrough).joinToString(" ")) }
		return names.warning
	}

	private fun changed(
		breakpoint: Breakpoint,
		warning: String?,
	) = encode(breakpoint, warning).put("saved", breakpoints.saved)

	private fun <T> hooked(block: () -> T): T =
		try {
			block()
		} catch (e: BreakpointsUnavailableException) {
			throw McpToolError(
				"SQL breakpoints need a newer sqlite-android.aar than the one in this app. Copy app/libs/sqlite-android.aar from a " +
					"new project made from the JavaScript in SQLite template, then build and run the app again.",
			)
		}

	/**
	 * Compares the names in the saved breakpoints with the app's databases, which were not open yet when the
	 * breakpoints were restored. Turns off one whose column is gone, and back on when it is there again.
	 */
	private fun checkRestored() {
		// It has found its table, whatever the last check said.
		val pausing = breakpoints.paused().mapTo(HashSet()) { it.breakpointId }
		for (b in breakpoints.list()) {
			if (b.restored && b.id in pausing) {
				restoredChecks[b.id] = RestoredCheck(tableCheck.databases(b.includeLibraryDatabases), null)
			}
		}
		for (b in breakpoints.list()) {
			val table = b.table
			if (!b.restored || !b.enabled || table == null) continue
			// A paused statement can lock the database, and list_breakpoints is how the user finds it.
			if (breakpoints.paused().isNotEmpty()) return
			val databases = tableCheck.databases(b.includeLibraryDatabases)
			val last = restoredChecks[b.id]
			// After a warning, look again: the app can create the table in a database that is open already.
			if (databases.isEmpty() || (last?.databases == databases && last.warning == null)) continue
			val names = tableCheck.check(table, b.includeLibraryDatabases)
			restoredChecks[b.id] = RestoredCheck(databases, names.warning)
			breakpoints.setOffReason(b.id, names.error)
		}
	}

	private fun listBreakpoints(): JSONObject {
		checkRestored()
		return JSONObject()
			.put("breakpoints", JSONArray(breakpoints.list().map { encode(it, if (it.restored) restoredChecks[it.id]?.warning else null) }))
			.put("paused", JSONArray(breakpoints.paused().map(::encodePaused)))
	}

	private fun removeBreakpoint(args: JSONObject): JSONObject {
		val id = requiredId(args)
		if (!breakpoints.remove(id)) throw noBreakpoint(id)
		return JSONObject().put("removed", id).put("saved", breakpoints.saved)
	}

	private fun resumeStatement(args: JSONObject): JSONObject {
		val record = booleanArg(args, "record")
		val stopAfter = booleanArg(args, "stop_after")
		if (args.isNull("id")) {
			if (stopAfter) throw McpToolError("stop_after needs the id of one statement.")
			return JSONObject().put("resumed", breakpoints.resumeAll(record))
		}
		val id = requiredId(args)
		if (stopAfter && breakpoints.paused().any { it.id == id && it.outcome != null }) {
			throw McpToolError("Statement $id has already run or failed, so it cannot stop after it again.")
		}
		if (stopAfter && breakpoints.paused().any { it.id == id && it.array?.skips == true }) {
			throw McpToolError("No item is left for statement $id, so it does not run and cannot stop after it.")
		}
		if (!breakpoints.resume(id, record, stopAfter)) throw notPaused(id)
		return JSONObject().put("resumed", 1)
	}

	private fun undoStatement(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val record = booleanArg(args, "record")
		requireUndoable(id)
		if (!breakpoints.resume(id, record, undo = true)) throw notPaused(id)
		return JSONObject().put("undone", id)
	}

	private fun requireUndoable(id: Long) {
		val statement = breakpoints.paused().find { it.id == id } ?: throw notPaused(id)
		if (statement.canUndo) return
		throw McpToolError(
			when {
				statement.outcome == null -> "Statement $id has not run yet, so nothing can be undone; use stop_after."
				statement.outcome.error != null -> "Statement $id failed, so there is nothing to undo."
				statement.outcome.changedRows == null -> "Statement $id cannot be undone: it is no write, or is already saved."
				statement.transaction.open -> "What statement $id changed cannot be undone alone; abort_transaction undoes the transaction."
				else -> "What statement $id changed is already saved. With stop_after a statement stops before that."
			},
		)
	}

	private fun explainStatement(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val statement = breakpoints.paused().find { it.id == id } ?: throw notPaused(id)
		val explanation = statement.explanation
		if (explanation == null || (explanation.tree == null && explanation.plan.isEmpty())) {
			throw McpToolError("Statement $id cannot be explained: ${explanation?.error ?: DatabaseTools.TREELESS}")
		}
		val plan = explanation.plan.map { JSONObject().put("id", it.id).put("parent", it.parent).put("detail", it.detail) }
		return JSONObject()
			.put("id", id)
			.put("plan", JSONArray(plan))
			.put("tree", explanation.tree ?: JSONObject.NULL)
			.put("error", explanation.error ?: JSONObject.NULL)
	}

	private fun queryArray(
		args: JSONObject,
		deadline: Long?,
		cancel: McpCancel,
	): JSONObject {
		val id = requiredId(args)
		val sql = if (args.isNull("sql")) "SELECT * FROM ${StatementArrayQuery.TABLE}" else stringArg(args, "sql")
		val offset = intArg(args, "offset", 0, 0, Long.MAX_VALUE)
		val maxRows = intArg(args, "max_rows", DatabaseTools.DEFAULT_MAX_ROWS.toLong(), 1, DatabaseTools.MAX_ROWS.toLong()).toInt()
		val (statement, array) = pausedArray(id)
		val limits =
			QueryLimits(maxRows, DatabaseTools.MAX_TEXT_BYTES, DatabaseTools.MAX_BLOB_BYTES, DatabaseTools.MAX_TOTAL_BYTES)
		val result =
			try {
				arrayQuery.query(
					array,
					StatementArrayQuery.columnsOf(statement),
					sql,
					offset,
					limits,
					deadline ?: (clock() + DatabaseTools.DEADLINE_MS),
				) { connection, block -> cancel.onCancel { connection.interrupt() }.use { block() } }
			} catch (e: DebugEngineException) {
				throw McpToolError(e.message ?: "SQLite error ${e.sqliteCode}", JSONObject().put("sqlite_code", e.sqliteCode))
			}
		// The connection can write, but what it changes is gone with the table.
		if (result.columns.isEmpty()) throw McpToolError("sql must be a query, such as a SELECT. edit_statement_array changes the array.")
		return DatabaseTools.encodeResult(result, offset).put("items_left_out", array.size - array.rows.size)
	}

	private fun queryTransaction(
		args: JSONObject,
		deadline: Long?,
		cancel: McpCancel,
	): JSONObject {
		val sql = if (args.isNull("sql")) "SELECT * FROM changed_rows" else stringArg(args, "sql")
		val offset = intArg(args, "offset", 0, 0, Long.MAX_VALUE)
		val result = runSql(args, sql, offset, deadline, cancel, writes = false)
		return DatabaseTools.encodeResult(result.rows, offset).put("changed_rows_left_out", result.changesLeftOut)
	}

	private fun editTransaction(
		args: JSONObject,
		deadline: Long?,
		cancel: McpCancel,
	): JSONObject {
		val id = requiredId(args)
		val statement = breakpoints.paused().find { it.id == id } ?: throw notPaused(id)
		if (!statement.transaction.open) {
			throw McpToolError("Statement $id is not in a transaction. Use execute to change saved rows.")
		}
		val result = runSql(args, stringArg(args, "sql"), 0, deadline, cancel, writes = true)
		return DatabaseTools.encodeWrite(ExecuteResult(result.changes, result.lastInsertRowid, result.rows))
	}

	private fun runSql(
		args: JSONObject,
		sql: String,
		offset: Long,
		deadline: Long?,
		cancel: McpCancel,
		writes: Boolean,
	): TransactionResult {
		val id = requiredId(args)
		val bind = DatabaseTools.bindArgs(args)
		val maxRows = intArg(args, "max_rows", DatabaseTools.DEFAULT_MAX_ROWS.toLong(), 1, DatabaseTools.MAX_ROWS.toLong()).toInt()
		val limits =
			QueryLimits(maxRows, DatabaseTools.MAX_TEXT_BYTES, DatabaseTools.MAX_BLOB_BYTES, DatabaseTools.MAX_TOTAL_BYTES)
		val result =
			try {
				breakpoints.runSql(
					id,
					sql,
					bind.values,
					bind.names,
					offset,
					limits,
					deadline ?: (clock() + DatabaseTools.DEADLINE_MS),
					writes,
					cancel::onCancel,
				)
			} catch (e: DebugEngineException) {
				throw McpToolError(e.message ?: "SQLite error ${e.sqliteCode}", JSONObject().put("sqlite_code", e.sqliteCode))
			} catch (e: StatementBreakpoints.TransactionLostException) {
				throw McpToolError(
					"${e.message?.let { "$it. " }.orEmpty()}SQLite rolled the app's whole transaction back. " +
						"Statement $id fails when it is resumed.",
					JSONObject().put("transaction_lost", true),
				)
			}
		return result ?: throw notPaused(id)
	}

	private fun pausedArray(id: Long): Pair<PausedStatement, StatementArray> {
		val statement = breakpoints.paused().find { it.id == id } ?: throw notPaused(id)
		val array = statement.array ?: throw McpToolError("Statement $id is part of no array of Room, bulkInsert or applyBatch.")
		if (StatementArrayQuery.columnsOf(statement).size > StatementArrayQuery.MAX_COLUMNS) {
			throw McpToolError("The items of statement $id have more than ${StatementArrayQuery.MAX_COLUMNS} values, too many for a table.")
		}
		return statement to array
	}

	private fun editArray(
		args: JSONObject,
		deadline: Long?,
	): JSONObject {
		val id = requiredId(args)
		val reset = booleanArg(args, "reset")
		val sql = if (args.isNull("sql")) null else stringArg(args, "sql")
		if (sql == null && !reset) throw McpToolError("Give sql, reset, or both.")
		requireEditable(id, pausedArray(id))
		if (reset) breakpoints.resetArray(id) ?: throw notPaused(id)
		val (statement, array) = pausedArray(id)
		if (sql == null) return encodePaused(statement).put("changed_items", 0)
		val ran = statement.outcome != null
		val edit =
			try {
				arrayEditor.edit(
					array.remaining(ran),
					StatementArrayQuery.columnsOf(statement),
					sql,
					deadline ?: (clock() + DatabaseTools.DEADLINE_MS),
				)
			} catch (e: DebugEngineException) {
				throw McpToolError(e.message ?: "SQLite error ${e.sqliteCode}", JSONObject().put("sqlite_code", e.sqliteCode))
			} catch (e: StatementArrayEditor.TooLargeException) {
				throw McpToolError(
					"The array would be too large: at most ${StatementArray.MAX_ROWS} items not stored yet, and about " +
						"${2 * StatementArray.MAX_BYTES / (1024 * 1024)} MiB. sql changed nothing.",
				)
			}
		array.refusal(ran, edit.rows)?.let { throw McpToolError("$it sql changed nothing.") }
		val edited =
			breakpoints.editArray(id, array, ran, edit.rows)
				?: throw McpToolError("Statement $id was resumed or edited in the meantime, so sql changed nothing.")
		return encodePaused(edited).put("changed_items", edit.changes)
	}

	private fun requireEditable(
		id: Long,
		paused: Pair<PausedStatement, StatementArray>,
	) {
		val (statement, array) = paused
		if (statement.arrayEditable) return
		if (statement.outcome?.error != null && array.editable) {
			throw McpToolError("Statement $id failed, so the app stores no more of its array.")
		}
		if (statement.sql.startsWith("COMMIT", ignoreCase = true)) {
			throw McpToolError(
				"The array of statement $id cannot be edited: its items are stored already, and this statement saves them. " +
					"edit_transaction changes the stored rows.",
			)
		}
		if (array.origin.columns != null) {
			throw McpToolError(
				"The array of statement $id cannot be edited: which of its items the content provider is storing is not known. " +
					"set_statement_args changes this statement.",
			)
		}
		throw McpToolError(
			"The array of statement $id cannot be edited: it is one of @Upsert, or this item is past the " +
				"${StatementArray.MAX_ROWS} items or ${StatementArray.MAX_BYTES / (1024 * 1024)} MiB that can be read, " +
				"or a type converter used Room too. " +
				"set_statement_args changes this item.",
		)
	}

	private fun encodeArray(
		statement: PausedStatement,
		array: StatementArray,
	) = JSONObject()
		.put("from", array.origin.source)
		.put("size", array.size)
		.put("index", array.index ?: JSONObject.NULL)
		.put("rows", array.rows.size)
		.put("editable", statement.arrayEditable)
		.put("edited", array.edited)
		.put("columns", JSONArray(StatementArrayQuery.columnsOf(statement).take(MAX_ARGS)))

	private fun setStatementArgs(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val reset = booleanArg(args, "reset")
		val raw = if (args.isNull("edits")) JSONArray() else args.opt("edits")
		val list = raw as? JSONArray ?: throw McpToolError("edits must be an array.")
		if (list.length() == 0 && !reset) throw McpToolError("Give edits, reset, or both.")
		val edits = mutableMapOf<Int, Any?>()
		for (i in 0 until list.length()) {
			val edit = list.opt(i) as? JSONObject ?: throw McpToolError("edits[$i] must be an object.")
			if (edit.isNull("index")) throw McpToolError("edits[$i] has no index.")
			val index = intArg(edit, "index", 0, 0, Int.MAX_VALUE.toLong()).toInt()
			if (index in edits) throw McpToolError("edits has index $index twice.")
			edits[index] = editedValue(edit, "edits[$i]")
		}
		val statement =
			try {
				breakpoints.edit(id, edits, reset)
			} catch (e: IndexOutOfBoundsException) {
				throw McpToolError("Statement $id has no value ${e.message}: indexes start at 0, and arg_count says how many there are.")
			} catch (e: IllegalStateException) {
				throw McpToolError("Statement $id has already run or failed, so its values can no longer change.")
			}
		return encodePaused(statement ?: throw notPaused(id))
	}

	private fun editedValue(
		edit: JSONObject,
		what: String,
	): Any? {
		// NULL has to be written out, so that a misspelt or forgotten value does not become one.
		if (edit.has("value") == edit.has("hex")) throw McpToolError("$what needs exactly one of value and hex.")
		if (edit.has("value")) return DatabaseTools.bindable(edit.opt("value"), "$what.value")
		return (edit.opt("hex") as? String)?.let(DatabaseTools::unhex) ?: throw McpToolError("$what.hex must be pairs of hex digits.")
	}

	private fun abortTransaction(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val statement = breakpoints.paused().find { it.id == id } ?: throw notPaused(id)
		if (!statement.transaction.open) {
			throw McpToolError("Statement $id is not in a transaction, so nothing can be rolled back; use fail_statement.")
		}
		if (!breakpoints.abortTransaction(id)) throw notPaused(id)
		return JSONObject().put("aborted", id)
	}

	private fun recordedStatements(args: JSONObject): JSONObject {
		val record = breakpoints.recorded(booleanArg(args, "clear"))
		return JSONObject()
			.put(
				"recorded",
				JSONArray(record.statements.map { encode(it).put("undone", it.undone).put("ms_ago", clock() - it.pausedAtMs) }),
			).put("dropped", record.dropped)
	}

	private fun failStatement(args: JSONObject): JSONObject {
		val id = requiredId(args)
		val name = stringArg(args, "error")
		val error = ERRORS[name] ?: throw McpToolError("There is no error $name; use one of ${ERRORS.keys.joinToString()}.")
		val text = if (args.isNull("message")) error.text else stringArg(args, "message")
		if (text.length > MAX_MESSAGE) throw McpToolError("message is longer than $MAX_MESSAGE characters.")
		val undo = args.isNull("undo") || booleanArg(args, "undo")
		if (undo && !args.isNull("undo")) requireUndoable(id)
		if (!breakpoints.fail(id, undo) { error.exception(text) }) throw notPaused(id)
		return JSONObject().put("failed", id).put("code", error.code)
	}

	private fun noBreakpoint(id: Long) = McpToolError("There is no breakpoint $id; list_breakpoints lists them.")

	private fun notPaused(id: Long) = McpToolError("Statement $id is not paused, or was already resumed; list_breakpoints lists them.")

	private fun requiredId(args: JSONObject): Long {
		if (args.isNull("id")) throw McpToolError("id is required.")
		return intArg(args, "id", 0, 1, Long.MAX_VALUE)
	}

	private fun encode(
		b: Breakpoint,
		warning: String?,
	) = BreakpointJson
		.encode(b)
		.put("enabled", b.active)
		.put("off_reason", b.offReason ?: JSONObject.NULL)
		.put("warning", warning ?: JSONObject.NULL)
		.put("expression_error", breakpoints.expressionError(b.id) ?: JSONObject.NULL)
		.put("condition_running", breakpoints.runningCondition(b.id)?.let(::encode) ?: JSONObject.NULL)
		.put("script_log", JSONArray(breakpoints.scriptLog(b.id)))

	private fun encode(c: RunningCondition) =
		JSONObject()
			.put("ms", c.ms)
			.put("thread", c.threadName)
			.put("main_thread", c.onMainThread)
			.put("at", c.at ?: JSONObject.NULL)

	private fun encode(a: TableAccess) =
		JSONObject()
			.put("table", a.table)
			.put("column", a.column ?: JSONObject.NULL)
			.put("verb", BreakpointJson.name(a.verb))
			.put("within", a.within ?: JSONObject.NULL)

	private fun encode(
		o: StatementOutcome,
		ranMs: Long,
	): JSONObject {
		val outcome =
			JSONObject()
				.put("ran_ms", ranMs)
				.put("error", o.error?.take(DatabaseTools.MAX_TEXT_BYTES) ?: JSONObject.NULL)
		val key =
			when (o.kind) {
				ResultKind.VALUE -> "value"
				ResultKind.INSERTED_ROW_ID -> "inserted_row_id"
				ResultKind.ROWS -> "rows"
				ResultKind.CHANGED_ROWS, null -> null
			}
		o.changedRows?.let { outcome.put("changed_rows", it) }
		return if (key == null || o.error != null) outcome else outcome.put(key, o.result)
	}

	private fun encodePaused(s: PausedStatement): JSONObject {
		val setting = if (s.outcome == null) EarlyPragmas.changedBy(s.sql) else null
		val warning =
			setting?.let {
				"SQLite carries out PRAGMA $it while it compiles it, before this pause, so the setting has already changed. " +
					"fail_statement gives the app an error but does not change it back."
			}
		return encode(s)
			.put("array", s.array?.let { encodeArray(s, it) } ?: JSONObject.NULL)
			.put("can_undo", s.canUndo)
			.put("paused_ms", clock() - s.pausedAtMs)
			.put("pragma_warning", warning ?: JSONObject.NULL)
	}

	private fun encode(s: PausedStatement): JSONObject {
		val args = s.args.take(MAX_ARGS).map(StatementArray::valueOf)
		val cut = JSONArray()
		val values =
			args.mapIndexed { i, v ->
				when {
					v is String && (v.length > DatabaseTools.MAX_TEXT_BYTES || i in s.cutArgs) -> {
						cut.put(i)
						v.take(DatabaseTools.MAX_TEXT_BYTES)
					}

					v is ByteArray && (v.size > DatabaseTools.MAX_BLOB_BYTES || i in s.cutArgs) -> {
						cut.put(i)
						DatabaseTools.encodeValue(v.copyOf(minOf(v.size, DatabaseTools.MAX_BLOB_BYTES)), truncated = true)
					}

					else -> {
						DatabaseTools.encodeValue(v)
					}
				}
			}
		val columns = args.indices.map { i -> s.argColumns.getOrNull(i)?.let { listOfNotNull(it.table, it.column).joinToString(".") } }
		val fragments = ParameterFragments.of(s.sql, args.indices.filter { columns[it] == null }.mapTo(mutableSetOf()) { it + 1 })
		return JSONObject()
			.put("id", s.id)
			.put("breakpoint_id", s.breakpointId)
			.put("matched_table", s.access?.let(::encode) ?: JSONObject.NULL)
			.put("database", s.database)
			.put("sql", s.sql.take(DatabaseTools.MAX_TEXT_BYTES))
			.put("sql_truncated", s.sql.length > DatabaseTools.MAX_TEXT_BYTES)
			.put("args", JSONArray(values))
			.put("arg_count", s.argCount)
			.put("storage_classes", DatabaseTools.storageClasses(args))
			.put("cut_args", cut)
			.put("edited_args", JSONArray(s.editedArgs.filter { it < args.size }.sorted()))
			.put("arg_columns", JSONArray(columns.map { it ?: JSONObject.NULL }))
			.put("arg_sql", JSONArray(args.indices.map { fragments[it + 1] ?: JSONObject.NULL }))
			.put("thread", s.threadName)
			.put("main_thread", s.onMainThread)
			.put("in_transaction", s.transaction.open)
			.put("holds_write_lock", s.transaction.writes)
			.put("lock_warning", lockWarning(s) ?: JSONObject.NULL)
			.put("outcome", s.outcome?.let { encode(it, s.ranMs) } ?: JSONObject.NULL)
			.put("sqlite_messages", JSONArray(s.messages))
	}

	private fun lockWarning(s: PausedStatement) =
		when {
			!s.transaction.writes -> null
			s.transaction.open -> LOCK_WARNING
			else -> UNSAVED_WARNING
		}
}
