package org.appdevforall.sqlitedebugger.mcp

import android.database.sqlite.SQLiteAbortException
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabaseLockedException
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.sqlitedebugger.engine.AppConnection
import org.appdevforall.sqlitedebugger.engine.AppLocks
import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.engine.BreakpointsUnavailableException
import org.appdevforall.sqlitedebugger.engine.ConditionTooSlowException
import org.appdevforall.sqlitedebugger.engine.DebugEngineException
import org.appdevforall.sqlitedebugger.engine.ExecuteResult
import org.appdevforall.sqlitedebugger.engine.ExpressionCheck
import org.appdevforall.sqlitedebugger.engine.ExpressionSql
import org.appdevforall.sqlitedebugger.engine.FakeDebugEngine
import org.appdevforall.sqlitedebugger.engine.JavaScript
import org.appdevforall.sqlitedebugger.engine.JavaScriptHost
import org.appdevforall.sqlitedebugger.engine.ParameterColumn
import org.appdevforall.sqlitedebugger.engine.PlanStep
import org.appdevforall.sqlitedebugger.engine.QueryLimits
import org.appdevforall.sqlitedebugger.engine.QueryResult
import org.appdevforall.sqlitedebugger.engine.ResultKind
import org.appdevforall.sqlitedebugger.engine.StatementArray
import org.appdevforall.sqlitedebugger.engine.StatementArrayEditor
import org.appdevforall.sqlitedebugger.engine.StatementArrayQuery
import org.appdevforall.sqlitedebugger.engine.StatementBreakpoints
import org.appdevforall.sqlitedebugger.engine.StatementCallback
import org.appdevforall.sqlitedebugger.engine.StatementExplanation
import org.appdevforall.sqlitedebugger.engine.StatementHook
import org.appdevforall.sqlitedebugger.engine.StatementOutcome
import org.appdevforall.sqlitedebugger.engine.TableAccess
import org.appdevforall.sqlitedebugger.engine.TableCondition
import org.appdevforall.sqlitedebugger.engine.TableConditionCheck
import org.appdevforall.sqlitedebugger.engine.TableVerb
import org.appdevforall.sqlitedebugger.engine.TransactionResult
import org.appdevforall.sqlitedebugger.engine.TransactionSql
import org.appdevforall.sqlitedebugger.engine.TransactionState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class BreakpointToolsTest {
	private var hookMissing = false
	private var callback: StatementCallback? = null
	private val hook =
		object : StatementHook {
			override fun install(callback: StatementCallback?) {
				if (hookMissing) throw BreakpointsUnavailableException("old", NoClassDefFoundError())
				this@BreakpointToolsTest.callback = callback
			}
		}
	private var accesses =
		listOf(
			TableAccess(TableVerb.INSERT, "log", null, "on_delete"),
			TableAccess(TableVerb.DELETE, "user", null, null),
			TableAccess(TableVerb.READ, "user", "id", null),
		)
	private var userColumns = listOf("id", "name")
	private var queries = 0
	private var diskFull = false
	private val engine =
		FakeDebugEngine({ _, _, sql, _ ->
			queries++
			val rows =
				when {
					"sqlite_master" in sql -> listOf("log", "user")
					"HAVING" in sql -> listOf("id")
					else -> userColumns
				}
			QueryResult(listOf("name"), rows.map { listOf(it) }, 0, false)
		}).apply { appConnections += AppConnection(1, "/data/a.db", false, false, 0, 0) }
	private var now = 1000L
	private var transaction = TransactionState()
	private var undoable = false
	private val ended = CopyOnWriteArrayList<Boolean>()
	private val tracked = CopyOnWriteArrayList<Boolean>()
	private val locks =
		object : AppLocks {
			override fun transaction(sqlite3: Long) = transaction

			override fun pauseWithLocks(begins: Boolean) = Unit

			override fun waitOutPauses(
				sqlite3: Long,
				on: Boolean,
			) = Unit

			override fun waitedOutMs(sqlite3: Long) = 0L

			override fun abortTransaction(sqlite3: Long) {
				transaction = TransactionState(open = true)
			}

			override fun endAbortedTransaction(sqlite3: Long) = Unit

			override fun running(sqlite3: Long) = false

			override fun trackChanges(
				sqlite3: Long,
				on: Boolean,
			) {
				tracked += on
			}

			override fun beginUndo(
				sqlite3: Long,
				sql: String,
			) = undoable

			override fun endUndo(
				sqlite3: Long,
				undo: Boolean,
			) {
				ended += undo
			}
		}
	private val sqlRun = CopyOnWriteArrayList<List<Any?>>()
	private var sqlEffect: () -> Unit = {}
	private val transactionSql =
		object : TransactionSql {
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
				sqlRun += listOf(sql, args, argNames, offset, limits.maxRows, writes)
				sqlEffect()
				if (writes) return TransactionResult(QueryResult(emptyList(), emptyList(), 0, false), 2, null, 4)
				return TransactionResult(QueryResult(listOf("a"), listOf(listOf(1L)), 0, true), 2, null, 4)
			}

			override fun interrupt(sqlite3: Long) = true
		}
	private var scriptError: (String) -> String? = { null }

	private val javaScript =
		object : JavaScript {
			override fun check(source: String) = scriptError(source)

			override fun evaluate(
				source: String,
				args: List<Any?>,
				values: Map<String, Any?>,
				host: JavaScriptHost,
				limitMs: Int,
				run: Long,
			): Boolean = throw ConditionTooSlowException(limitMs)

			override fun stop(run: Long) = Unit
		}

	private val expressions =
		object : ExpressionSql {
			override fun evaluate(
				sqlite3: Long,
				sql: String,
				args: List<Any?>,
			) = evaluate(args)

			override fun interrupter(sqlite3: Long): () -> Unit = {}

			override fun columnType(
				sqlite3: Long,
				table: String,
				column: String,
			) = null
		}
	private val breakpoints =
		StatementBreakpoints(hook, { _, _ ->
			accesses
		}, { _, _, _ -> columns }, { _, _ -> explanation }, { _, _ -> changedRows }, onMainThread = {
			true
		}, clock = { now }, save = { if (diskFull) throw IOException("full") }, locks = locks, statementArray = {
			array
		}, transactionSql = transactionSql, expressions = expressions, javaScript = javaScript)
	private var evaluate: (List<Any?>) -> Boolean = { true }
	private var columns = emptyList<ParameterColumn?>()
	private var array: StatementArray? = null

	@Volatile private var changedRows: Long? = null
	private var explanation = StatementExplanation("SELECT", listOf(PlanStep(2, 0, "SCAN foo")), null)
	private val log = mutableListOf<String>()
	private val tools =
		BreakpointTools(
			breakpoints,
			TableConditionCheck(
				engine,
			),
			StatementArrayQuery(engine),
			StatementArrayEditor(engine),
			ExpressionCheck(engine),
			javaScript,
			{
				now
			},
			{ log += it },
		).tools().associateBy { it.name }

	@After
	fun resumeLeftovers() {
		breakpoints.resumeAll()
	}

	private fun call(
		name: String,
		vararg args: Pair<String, Any?>,
	): JSONObject = tools.getValue(name).run(JSONObject().apply { args.forEach { put(it.first, it.second) } }, null, McpCancel())

	private fun error(
		name: String,
		vararg args: Pair<String, Any?>,
	): String = assertThrows(McpToolError::class.java) { call(name, *args) }.message!!

	private fun pauseApp(
		sql: String,
		vararg args: Any?,
	): Thread {
		val before = breakpoints.paused().size
		val app =
			thread(isDaemon = true, name = "app") {
				ranWith = callback!!.before("/data/a.db", sql, arrayOf(*args), 1L)
				Thread.sleep(runMs)
				callback?.after(1L, outcome)
			}
		while (breakpoints.paused().size == before && app.isAlive) Thread.sleep(2)
		return app
	}

	@Volatile private var ranWith: Array<Any?>? = null

	@Volatile private var runMs = 0L

	@Volatile private var outcome = StatementOutcome(null, 0, null)

	private fun paused(): JSONArray = call("list_breakpoints").getJSONArray("paused")

	private fun awaitOutcome(): JSONObject {
		while (true) {
			val s = paused().optJSONObject(0)
			if (s != null && !s.isNull("outcome")) return s
			Thread.sleep(2)
		}
	}

	@Test
	fun theArrayAStatementIsPartOfCanBeQueried() {
		array = StatementArray(3, 1, listOf(StatementArray.Row(0, listOf(1L, "a")), StatementArray.Row(1, listOf(2L, "b"))))
		columns = listOf(ParameterColumn("foo", "id"), null)
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?, ?)", 2L, "b")
		val s = paused().getJSONObject(0)
		assertThat(s.getJSONObject("array").toString())
			.isEqualTo("""{"from":"Room","size":3,"index":1,"rows":2,"editable":false,"edited":false,"columns":["id","arg_1"]}""")
		val id = s.getLong("id")

		val result = QueryResult(listOf("array_index", "id"), listOf(listOf(0L, 1L), listOf(1L, 2L), listOf(2L, 3L)), 0, false)
		val asked = mutableListOf<String>()
		engine.answer = { path, _, sql, _ ->
			asked += "$path $sql"
			result
		}
		val answer = call("query_statement_array", "id" to id, "sql" to "SELECT * FROM array WHERE id = 1", "offset" to 1, "max_rows" to 1)
		assertThat(answer.getJSONArray("rows").toString()).isEqualTo("[[1,2]]")
		assertThat(answer.getLong("next_offset")).isEqualTo(2)
		assertThat(answer.getInt("items_left_out")).isEqualTo(1)
		assertThat(
			engine.queries
				.last()
				.second.maxRows,
		).isEqualTo(1)
		call("query_statement_array", "id" to id)
		assertThat(asked).containsExactly(":memory: SELECT * FROM array WHERE id = 1", ":memory: SELECT * FROM array").inOrder()
		assertThat(paused().length()).isEqualTo(1)

		engine.answer = { _, _, _, _ -> QueryResult(emptyList(), emptyList(), 0, false) }
		assertThat(error("query_statement_array", "id" to id, "sql" to "DELETE FROM array")).contains("must be a query")
		engine.answer = { _, _, _, _ -> throw DebugEngineException(1, "no such column: x") }
		val e = assertThrows(McpToolError::class.java) { call("query_statement_array", "id" to id, "sql" to "SELECT x FROM array") }
		assertThat(e.message).isEqualTo("no such column: x")
		assertThat(e.details!!.getInt("sqlite_code")).isEqualTo(1)
		assertThat(error("query_statement_array", "id" to 99)).contains("not paused")

		call("resume_statement", "id" to id, "record" to true)
		val recorded = call("get_recorded_statements").getJSONArray("recorded").getJSONObject(0)
		assertThat(recorded.has("array")).isFalse()
	}

	@Test
	fun anExpressionIsCheckedWhenItIsSet() {
		val answer = engine.answer
		var refusal: String? = null
		var code = 1
		val checked = mutableListOf<String>()
		engine.answer = { path, writable, sql, args ->
			if (path == ":memory:") {
				checked += sql
				refusal?.let { throw DebugEngineException(code, it) }
			}
			answer(path, writable, sql, args)
		}
		val b = call("set_breakpoint", "expression" to ":name = 'a' AND ?1 > 5")
		assertThat(checked).containsExactly("EXPLAIN SELECT (?1 = 'a' AND ?2 > 5\n) IS TRUE")
		assertThat(b.getString("expression")).isEqualTo(":name = 'a' AND ?1 > 5")
		assertThat(b.isNull("warning")).isTrue()
		assertThat(b.isNull("expression_error")).isTrue()

		assertThat(call("set_breakpoint", "expression" to ":nam = 'a'").getString("warning")).contains("Did you mean name?")
		refusal = "no such function: f"
		assertThat(call("set_breakpoint", "expression" to "f(?1)").getString("warning")).contains("no such function: f")
		refusal = "no such column: price"
		val count = breakpoints.list().size
		assertThat(error("set_breakpoint", "expression" to "price > 5")).contains("no such column: price. Write :name")
		refusal = "near \"AND\": syntax error"
		assertThat(error("set_breakpoint", "expression" to "?1 AND AND 2")).contains("syntax error")
		assertThat(error("enable_breakpoint", "id" to b.getLong("id"))).contains("syntax error")
		assertThat(error("set_breakpoint", "expression" to "?1 IN (SELECT id FROM user)")).contains("subquery")
		assertThat(error("set_breakpoint", "expression" to " ")).isEqualTo("expression is blank.")
		assertThat(breakpoints.list()).hasSize(count)

		code = 21
		refusal = "no app connection has opened yet"
		assertThat(call("set_breakpoint", "expression" to "?1 > 5").getString("warning")).contains("no app connection has opened yet")
	}

	@Test
	fun javaScriptIsCheckedWhenItIsSetAndStoppedWhenItRunsOn() {
		scriptError = { "SyntaxError: x" }
		assertThat(error("set_breakpoint", "javascript" to "args[0] >")).contains("SyntaxError: x")
		assertThat(error("set_breakpoint", "javascript" to " ")).isEqualTo("javascript is blank.")
		assertThat(breakpoints.list()).isEmpty()
		scriptError = { null }
		assertThat(call("set_breakpoint", "javascript" to "args[0] > 5").getString("javascript")).isEqualTo("args[0] > 5")
		pauseApp("INSERT INTO foo VALUES(?)", 2L).join(10_000)
		val listed = call("list_breakpoints").getJSONArray("breakpoints").getJSONObject(0)
		assertThat(listed.getString("off_reason")).contains("did not end")
		assertThat(listed.getJSONArray("script_log").length()).isEqualTo(0)
		assertThat(paused().length()).isEqualTo(0)
	}

	@Test
	fun theTimeLimitOfAConditionIsTheUsers() {
		val set = call("set_breakpoint", "expression" to "f(?1)", "condition_timeout_ms" to 0)
		assertThat(set.getInt("condition_timeout_ms")).isEqualTo(0)
		assertThat(set.isNull("condition_running")).isTrue()
		assertThat(call("set_breakpoint", "expression" to "1").getInt("condition_timeout_ms")).isEqualTo(1000)
		assertThat(call("set_breakpoint", "sql_pattern" to "zzz").isNull("condition_timeout_ms")).isTrue()
		assertThat(error("set_breakpoint", "sql_pattern" to "a", "condition_timeout_ms" to 5)).contains("neither is given")
		assertThat(error("set_breakpoint", "expression" to "1", "condition_timeout_ms" to -1)).contains("condition_timeout_ms")

		evaluate = { Thread.sleep(60_000).let { true } }
		val app = thread(isDaemon = true) { callback!!.before("/data/a.db", "INSERT INTO foo VALUES(?)", arrayOf(2L), 1L) }

		fun running() = call("list_breakpoints").getJSONArray("breakpoints").getJSONObject(0).optJSONObject("condition_running")
		val deadline = System.nanoTime() + 10_000_000_000
		while (running() == null && System.nanoTime() < deadline) Thread.sleep(5)
		assertThat(running()!!.getBoolean("main_thread")).isTrue()
		call("remove_breakpoint", "id" to set.getLong("id"))
		evaluate = { false }
		app.join(10_000)
		assertThat(app.isAlive).isFalse()
	}

	@Test
	fun anUnfinishedScriptIsNotBlamedOnTheDebuggersParenthesis() {
		scriptError = { if (it.endsWith("0")) null else "SyntaxError: unexpected token in expression: ')'" }
		assertThat(error("set_breakpoint", "javascript" to "args[0] >"))
			.isEqualTo("javascript cannot be used: it ends too early, where a value must follow.")
		scriptError = { "SyntaxError: unexpected token in expression: ')'" }
		assertThat(error("set_breakpoint", "javascript" to "args[0] > )")).contains("')'")
	}

	@Test
	fun anExpressionThatFailedShowsInTheList() {
		val id = call("set_breakpoint", "expression" to "f(?1)").getLong("id")
		evaluate = { throw DebugEngineException(1, "no such function: f") }
		pauseApp("INSERT INTO foo VALUES(?)", 2L).join(10_000)
		val listed = call("list_breakpoints").getJSONArray("breakpoints").getJSONObject(0)
		assertThat(listed.getLong("id")).isEqualTo(id)
		assertThat(listed.getString("expression_error")).isEqualTo("no such function: f")
		assertThat(paused().length()).isEqualTo(0)
	}

	@Test
	fun aQueryOfAnArrayCanBeCancelled() {
		array = StatementArray(1, 0, listOf(StatementArray.Row(0, listOf(1L))))
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val args = JSONObject().put("id", paused().getJSONObject(0).getLong("id"))
		val cancel = McpCancel().apply { cancel("gone") }
		val e = assertThrows(McpToolError::class.java) { tools.getValue("query_statement_array").run(args, null, cancel) }
		assertThat(e.details!!.getInt("sqlite_code")).isEqualTo(DebugEngineException.SQLITE_INTERRUPT)
	}

	@Test
	fun aStatementThatIsPartOfNoArraySaysSo() {
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val s = paused().getJSONObject(0)
		assertThat(s.isNull("array")).isTrue()
		assertThat(error("query_statement_array", "id" to s.getLong("id"))).contains("no array")
	}

	@Test
	fun aStatementStopsAfterItRanWithItsOutcome() {
		call("set_breakpoint", "sql_pattern" to "foo")
		for ((kind, key) in mapOf(
			ResultKind.VALUE to "value",
			ResultKind.INSERTED_ROW_ID to "inserted_row_id",
			ResultKind.ROWS to "rows",
		)) {
			outcome = StatementOutcome(kind, 5_000_000_000, null)
			val app = pauseApp("DELETE FROM foo WHERE id = ?", 1L)
			val first = paused().getJSONObject(0)
			assertThat(first.isNull("outcome")).isTrue()
			call("resume_statement", "id" to first.getLong("id"), "stop_after" to true)

			val s = awaitOutcome()
			assertThat(s.getLong("id")).isEqualTo(first.getLong("id"))
			val shown = s.getJSONObject("outcome")
			assertThat(shown.keys().asSequence().toSet()).containsExactly("ran_ms", "error", key)
			assertThat(shown.getLong(key)).isEqualTo(5_000_000_000)
			assertThat(shown.isNull("error")).isTrue()
			val id = s.getLong("id")
			assertThat(error("resume_statement", "id" to id, "stop_after" to true)).contains("already run")
			assertThat(error("set_statement_args", "id" to id, "reset" to true)).contains("already run")
			call("resume_statement", "id" to id, "record" to true)
			app.join(10_000)
			assertThat(app.isAlive).isFalse()
			val recorded = call("get_recorded_statements", "clear" to true).getJSONArray("recorded").getJSONObject(0)
			assertThat(recorded.getJSONObject("outcome").getLong(key)).isEqualTo(5_000_000_000)
		}
	}

	@Test
	fun aWriteThatStoppedAfterItRanIsUndoneOnRequestOrWithAnError() {
		undoable = true
		changedRows = 2
		call("set_breakpoint", "min_rows" to 1)
		transaction = TransactionState(locks = true, writes = true)
		var app = pauseApp("DELETE FROM foo")
		var s = paused().getJSONObject(0)
		assertThat(s.getBoolean("can_undo")).isTrue()
		assertThat(s.getBoolean("in_transaction")).isFalse()
		assertThat(s.getString("lock_warning")).contains("undo_statement")
		assertThat(call("undo_statement", "id" to s.getLong("id"), "record" to true).getLong("undone")).isEqualTo(s.getLong("id"))
		app.join(10_000)
		assertThat(ended).containsExactly(true)
		val recorded = call("get_recorded_statements", "clear" to true).getJSONArray("recorded").getJSONObject(0)
		assertThat(recorded.getBoolean("undone")).isTrue()

		for ((undo, expected) in mapOf(null to true, true to true, false to false)) {
			ended.clear()
			val thrown =
				failWith(*listOfNotNull("error" to "constraint", undo?.let { "undo" to it }).toTypedArray(), sql = "DELETE FROM foo")
			assertThat(thrown).isInstanceOf(SQLiteConstraintException::class.java)
			assertThat(ended).containsExactly(expected)
		}

		undoable = false
		for ((state, why) in mapOf(TransactionState() to "already saved", TransactionState(open = true) to "abort_transaction")) {
			transaction = state
			app = pauseApp("DELETE FROM foo")
			s = paused().getJSONObject(0)
			assertThat(s.getBoolean("can_undo")).isFalse()
			val id = s.getLong("id")
			assertThat(error("undo_statement", "id" to id)).contains(why)
			assertThat(error("fail_statement", "id" to id, "error" to "constraint", "undo" to true)).contains(why)
			call("resume_statement")
			app.join(10_000)
		}
		call("set_breakpoint", "sql_pattern" to "delete")
		app = pauseApp("DELETE FROM foo")
		assertThat(error("undo_statement", "id" to paused().getJSONObject(0).getLong("id"))).contains("has not run yet")
	}

	@Test
	fun theRowsAStatementChangedAreShownBesideWhatTheAppAskedForAndNeverAnEarlierStatements() {
		call("set_breakpoint", "min_rows" to 0)
		changedRows = 3
		outcome = StatementOutcome(ResultKind.INSERTED_ROW_ID, 7, null)
		var app = pauseApp("INSERT INTO foo SELECT * FROM bar")
		var shown = paused().getJSONObject(0).getJSONObject("outcome")
		assertThat(shown.getLong("changed_rows")).isEqualTo(3)
		assertThat(shown.getLong("inserted_row_id")).isEqualTo(7)
		call("resume_statement")
		app.join(10_000)

		call("set_breakpoint", "sql_pattern" to "create")
		changedRows = null
		outcome = StatementOutcome(ResultKind.CHANGED_ROWS, 3, null)
		app = pauseApp("CREATE TABLE foo(a)")
		call("resume_statement", "id" to paused().getJSONObject(0).getLong("id"), "stop_after" to true)
		shown = awaitOutcome().getJSONObject("outcome")
		assertThat(shown.keys().asSequence().toSet()).containsExactly("ran_ms", "error")
		call("resume_statement")
		app.join(10_000)
		assertThat(app.isAlive).isFalse()
	}

	@Test
	fun aRowCountAloneStopsAStatementAfterItRan() {
		val set = call("set_breakpoint", "min_rows" to 2)
		assertThat(set.getLong("min_rows")).isEqualTo(2)
		assertThat(set.isNull("max_rows")).isTrue()
		call("remove_breakpoint", "id" to set.getLong("id"))

		val none = call("set_breakpoint", "max_rows" to 0)
		assertThat(none.getLong("min_rows")).isEqualTo(0)
		assertThat(none.getLong("max_rows")).isEqualTo(0)
		outcome = StatementOutcome(ResultKind.ROWS, 0, null)
		val app = pauseApp("SELECT 1")
		assertThat(paused().getJSONObject(0).getJSONObject("outcome").getLong("rows")).isEqualTo(0)
		call("resume_statement")
		app.join(10_000)
		assertThat(app.isAlive).isFalse()

		assertThat(error("set_breakpoint", "min_rows" to 3, "max_rows" to 2)).contains("min_rows must not be more")
		assertThat(error("set_breakpoint", "min_rows" to -1)).contains("min_rows must be between 0")
		assertThat(error("set_breakpoint", "max_rows" to 1, "only_if_failed" to true)).contains("only_if_failed cannot go")
		assertThat(error("set_breakpoint")).contains("max_rows")
	}

	@Test
	fun atCommitGoesOnlyWithConditionsOnAStatement() {
		val set = call("set_breakpoint", "sql_pattern" to "insert", "at_commit" to true)
		assertThat(set.getBoolean("at_commit")).isTrue()
		assertThat(breakpoints.list().single().atCommit).isTrue()
		for (other in listOf("slower_than_ms" to 5, "only_if_failed" to true, "min_rows" to 1)) {
			assertThat(error("set_breakpoint", "at_commit" to true, other)).contains("at_commit cannot go with")
		}
		assertThat(error("set_breakpoint", "sql_pattern" to "x", "at_commit" to true, "if_write_locked" to "record"))
			.contains("must be pause")
		assertThat(error("set_breakpoint", "at_commit" to true)).contains("sql_pattern .* matches everything")
	}

	@Test
	fun aPausedTransactionCanBeQueriedAndEdited() {
		call("set_breakpoint", "sql_pattern" to "commit")
		transaction = TransactionState(open = true, locks = true, writes = true)
		val app = pauseApp("COMMIT;")
		val id = paused().getJSONObject(0).getLong("id")

		val rows = call("query_transaction", "id" to id, "offset" to 3, "max_rows" to 5)
		assertThat(rows.getJSONArray("rows").toString()).isEqualTo("[[1]]")
		assertThat(rows.getLong("next_offset")).isEqualTo(4)
		assertThat(rows.getLong("changed_rows_left_out")).isEqualTo(4)
		val edit = call("edit_transaction", "id" to id, "sql" to "DELETE FROM t WHERE a = :a", "args" to JSONObject().put("a", "x"))
		assertThat(edit.getLong("changes")).isEqualTo(2)
		assertThat(edit.isNull("last_insert_rowid")).isTrue()
		assertThat(edit.has("rows")).isFalse()
		assertThat(sqlRun)
			.containsExactly(
				listOf("SELECT * FROM changed_rows", emptyList<Any?>(), null, 3L, 5, false),
				listOf("DELETE FROM t WHERE a = :a", listOf("x"), listOf("a"), 0L, DatabaseTools.DEFAULT_MAX_ROWS, true),
			).inOrder()

		assertThat(error("edit_transaction", "id" to id)).contains("sql is required")
		sqlEffect = { throw DebugEngineException(1, "no such table: y") }
		assertThat(error("query_transaction", "id" to id, "sql" to "SELECT * FROM y")).isEqualTo("no such table: y")
		sqlEffect = {
			transaction = TransactionState()
			throw DebugEngineException(13, "disk full")
		}
		val lost = assertThrows(McpToolError::class.java) { call("edit_transaction", "id" to id, "sql" to "DELETE FROM t") }
		assertThat(lost.message)
			.isEqualTo("disk full. SQLite rolled the app's whole transaction back. Statement $id fails when it is resumed.")
		assertThat(lost.details!!.getBoolean("transaction_lost")).isTrue()

		callback = null
		breakpoints.resumeAll()
		app.join(10_000)
		assertThat(error("query_transaction", "id" to id)).contains("is not paused")
		assertThat(error("edit_transaction", "id" to id, "sql" to "x")).contains("is not paused")
	}

	@Test
	fun withoutATransactionSqlCanOnlyRead() {
		call("set_breakpoint", "sql_pattern" to "select")
		pauseApp("SELECT 1")
		val id = paused().getJSONObject(0).getLong("id")

		assertThat(error("edit_transaction", "id" to id, "sql" to "DELETE FROM t")).contains("not in a transaction")
		call("query_transaction", "id" to id)

		assertThat(sqlRun).hasSize(1)
	}

	@Test
	fun aTimeLimitAloneStopsASlowStatementAfterItRan() {
		val set = call("set_breakpoint", "slower_than_ms" to 20)
		assertThat(set.getInt("slower_than_ms")).isEqualTo(20)
		assertThat(set.isNull("sql_pattern")).isTrue()
		runMs = 40
		val app = pauseApp("SELECT 1")
		val outcome = paused().getJSONObject(0).getJSONObject("outcome")
		assertThat(outcome.getLong("ran_ms")).isAtLeast(40)
		call("resume_statement")
		app.join(10_000)
		assertThat(app.isAlive).isFalse()

		assertThat(error("set_breakpoint", "sql_pattern" to "x", "slower_than_ms" to 0)).contains("slower_than_ms")
		assertThat(error("set_breakpoint")).contains("slower_than_ms")
	}

	@Test
	fun aBreakpointOnFailureAloneStopsOnlyAStatementThatFailed() {
		assertThat(call("set_breakpoint", "sql_pattern" to "bar").getBoolean("only_if_failed")).isFalse()
		assertThat(call("set_breakpoint", "only_if_failed" to true).getBoolean("only_if_failed")).isTrue()
		val worked = pauseApp("SELECT 1")
		worked.join(10_000)
		assertThat(worked.isAlive).isFalse()

		outcome = StatementOutcome(null, 0, "SQLiteConstraintException: no")
		val app = pauseApp("SELECT 1")
		val statement = paused().getJSONObject(0)
		assertThat(statement.getJSONObject("outcome").getString("error")).isEqualTo("SQLiteConstraintException: no")
		assertThat(error("set_statement_args", "id" to statement.getLong("id"), "reset" to true)).contains("already run or failed")
		call("resume_statement")
		app.join(10_000)
		assertThat(app.isAlive).isFalse()

		assertThat(error("set_breakpoint", "only_if_failed" to false)).contains("only_if_failed")
		assertThat(error("set_breakpoint", "only_if_failed" to "yes")).contains("only_if_failed")
	}

	@Test
	fun aPragmaThatHasAlreadyTakenEffectIsWarnedAboutUntilItRan() {
		call("set_breakpoint", "sql_pattern" to "pragma")
		var app = pauseApp("PRAGMA cache_size = 1234")
		var statement = paused().getJSONObject(0)
		assertThat(statement.getString("pragma_warning")).contains("PRAGMA cache_size")
		call("resume_statement", "id" to statement.getLong("id"), "stop_after" to true)
		assertThat(awaitOutcome().isNull("pragma_warning")).isTrue()
		call("resume_statement")
		app.join(10_000)

		app = pauseApp("PRAGMA user_version = 3")
		statement = paused().getJSONObject(0)
		assertThat(statement.has("pragma_warning")).isTrue()
		assertThat(statement.isNull("pragma_warning")).isTrue()
		call("resume_statement")
		app.join(10_000)
	}

	@Test
	fun aStatementThatFailedShowsItsErrorAndNoResult() {
		call("set_breakpoint", "sql_pattern" to "foo")
		outcome = StatementOutcome(ResultKind.CHANGED_ROWS, 0, "SQLiteConstraintException: no")
		pauseApp("DELETE FROM foo")
		assertThat(error("resume_statement", "stop_after" to true)).contains("id")
		call("resume_statement", "id" to paused().getJSONObject(0).getLong("id"), "stop_after" to true)
		val shown = awaitOutcome().getJSONObject("outcome")
		assertThat(shown.getString("error")).isEqualTo("SQLiteConstraintException: no")
		assertThat(shown.has("changed_rows")).isFalse()
	}

	@Test
	fun eachBoundValueHasItsColumnOrTheSqlAroundIt() {
		call("set_breakpoint", "sql_pattern" to "limit")
		columns = listOf(ParameterColumn("foo", "id"), ParameterColumn(null, "b"), null, null)
		pauseApp("SELECT * FROM foo, (SELECT 1 AS b) WHERE id = ? AND b = ? AND f(id) = ? LIMIT ?", 1L, 2L, 3L, 4L)
		var s = paused().getJSONObject(0)
		assertThat(s.getJSONArray("arg_columns").toString()).isEqualTo("""["foo.id","b",null,null]""")
		assertThat(s.getJSONArray("arg_sql").toString()).isEqualTo("""[null,null,"f(id) = ?","LIMIT ?"]""")
		call("resume_statement")

		// As with an app whose SQLite cannot tell the columns
		columns = emptyList()
		pauseApp("SELECT * FROM foo WHERE id = ? LIMIT 1", 1L)
		s = paused().getJSONObject(0)
		assertThat(s.getJSONArray("arg_columns").toString()).isEqualTo("[null]")
		assertThat(s.getJSONArray("arg_sql").toString()).isEqualTo("""["id = ?"]""")
	}

	@Test
	fun thePausedStatementsPlanAndTreeAreShownWithSqlitesError() {
		call("set_breakpoint", "sql_pattern" to "select")
		pauseApp("SELECT 1")
		var id = paused().getJSONObject(0).getLong("id")
		assertThat(call("explain_statement", "id" to id).toString())
			.isEqualTo("""{"id":$id,"plan":[{"id":2,"parent":0,"detail":"SCAN foo"}],"tree":"SELECT","error":null}""")
		assertThat(paused().length()).isEqualTo(1)
		call("resume_statement")
		assertThat(error("explain_statement", "id" to id)).contains("is not paused")

		for (partly in listOf(
			StatementExplanation("SELECT", emptyList(), "no such column: a"),
			explanation.copy(tree = null, error = "too long"),
		)) {
			explanation = partly
			pauseApp("SELECT a")
			id = paused().getJSONObject(0).getLong("id")
			assertThat(call("explain_statement", "id" to id).getString("error")).isEqualTo(partly.error)
			call("resume_statement")
		}

		for ((error, why) in listOf(null to DatabaseTools.TREELESS, "syntax error" to "syntax error")) {
			explanation = StatementExplanation(null, emptyList(), error)
			pauseApp("SELECT 2")
			id = paused().getJSONObject(0).getLong("id")
			assertThat(error("explain_statement", "id" to id)).isEqualTo("Statement $id cannot be explained: $why")
			call("resume_statement")
		}
	}

	private fun edits(json: String) = "edits" to JSONArray(json)

	@Test
	fun aPausedStatementsValuesAreChangedByIndex() {
		call("set_breakpoint", "sql_pattern" to "update")
		val app = pauseApp("UPDATE t SET a = ?, b = ?, c = ?, d = ?", 1L, "b", 3.5, null)
		val id = "id" to paused().getJSONObject(0).getLong("id")

		val s =
			call(
				"set_statement_args",
				id,
				edits("""[{"index":0,"value":"1"},{"index":1,"value":null},{"index":2,"value":2},{"index":3,"hex":"00fF"}]"""),
			)
		assertThat(s.getString("storage_classes")).isEqualTo("tnib")
		assertThat(s.getJSONArray("args").getJSONObject(3).getString("hex")).isEqualTo("00ff")
		assertThat(s.getJSONArray("edited_args").toString()).isEqualTo("[0,1,2,3]")
		assertThat(s.toString()).isEqualTo(paused().getJSONObject(0).toString())

		assertThat(call("set_statement_args", id, "reset" to true).getString("storage_classes")).isEqualTo("itrn")
		call("set_statement_args", id, edits("""[{"index":2,"value":4.25}]"""))
		call("resume_statement", id)
		app.join(10_000)
		assertThat(ranWith!!.toList()).containsExactly(1L, "b", 4.25, null).inOrder()
		assertThat(error("set_statement_args", id, "reset" to true)).contains("is not paused")
	}

	@Test
	fun aRefusedChangeOfValuesChangesNothing() {
		call("set_breakpoint", "sql_pattern" to "update")
		pauseApp("UPDATE t SET a = ?, b = ?", 1L, 2L)
		val id = "id" to paused().getJSONObject(0).getLong("id")
		for ((edits, message) in listOf(
			"[]" to "Give edits, reset, or both",
			"[5]" to "edits[0] must be an object",
			"""[{"value":5}]""" to "edits[0] has no index",
			"""[{"index":0}]""" to "needs exactly one of value and hex",
			"""[{"index":0,"value":5,"hex":"00"}]""" to "needs exactly one of value and hex",
			"""[{"index":0,"value":[5]}]""" to "must be null, a number or a string",
			"""[{"index":0,"hex":"0"}]""" to "pairs of hex digits",
			"""[{"index":0,"hex":null}]""" to "pairs of hex digits",
			"""[{"index":-1,"value":5}]""" to "index must be between 0",
			"""[{"index":0,"value":5},{"index":0,"value":6}]""" to "index 0 twice",
			"""[{"index":0,"value":5},{"index":2,"value":5}]""" to "has no value 2",
		)) {
			assertThat(error("set_statement_args", id, edits(edits))).contains(message)
		}
		assertThat(error("set_statement_args", id, "edits" to "x")).contains("edits must be an array")
		assertThat(paused().getJSONObject(0).getJSONArray("args").toString()).isEqualTo("[1,2]")
		assertThat(paused().getJSONObject(0).getJSONArray("edited_args").length()).isEqualTo(0)
	}

	@Test
	fun aPauseThatHoldsTheWriteLockIsWarnedAboutAndCanBeAborted() {
		call("set_breakpoint", "sql_pattern" to "insert")
		var app = pauseApp("insert into t values (1)")
		var s = paused().getJSONObject(0)
		assertThat(s.getBoolean("in_transaction")).isFalse()
		assertThat(s.getBoolean("holds_write_lock")).isFalse()
		assertThat(s.isNull("lock_warning")).isTrue()
		assertThat(error("abort_transaction", "id" to s.getLong("id"))).contains("not in a transaction")
		call("resume_statement")
		app.join(10_000)

		transaction = TransactionState(open = true, locks = true, writes = true)
		var thrown: Throwable? = null
		app =
			thread(isDaemon = true) {
				thrown = runCatching { callback!!.before("/data/a.db", "insert into t values (2)", null, 1L) }.exceptionOrNull()
			}
		while (paused().length() == 0) Thread.sleep(2)
		s = paused().getJSONObject(0)
		assertThat(s.getBoolean("in_transaction")).isTrue()
		assertThat(s.getBoolean("holds_write_lock")).isTrue()
		assertThat(s.getString("lock_warning")).contains("abort_transaction")
		assertThat(call("abort_transaction", "id" to s.getLong("id")).getLong("aborted")).isEqualTo(s.getLong("id"))
		app.join(10_000)
		assertThat(thrown).isInstanceOf(SQLiteAbortException::class.java)
		assertThat(error("abort_transaction", "id" to s.getLong("id"))).contains("is not paused")
	}

	@Test
	fun statementsAreRecordedInsteadOfPausedWhileTheWriteLockIsHeld() {
		val set = call("set_breakpoint", "sql_pattern" to "insert", "if_write_locked" to "record")
		assertThat(set.getString("if_write_locked")).isEqualTo("record")
		assertThat(call("set_breakpoint", "sql_pattern" to "nothing").getString("if_write_locked")).isEqualTo("pause")
		assertThat(error("set_breakpoint", "sql_pattern" to "x", "if_write_locked" to "skip")).contains("use pause or record")

		transaction = TransactionState(open = true, locks = true, writes = true)
		callback!!.before("/data/a.db", "insert into t values (?, ?)", arrayOf(7, "x".repeat(9000)), 1L)
		now += 40
		val listed = call("get_recorded_statements", "clear" to true)
		assertThat(listed.getLong("dropped")).isEqualTo(0)
		val s = listed.getJSONArray("recorded").getJSONObject(0)
		assertThat(s.getLong("breakpoint_id")).isEqualTo(set.getLong("id"))
		assertThat(s.getLong("ms_ago")).isEqualTo(40)
		assertThat(s.has("paused_ms")).isFalse()
		assertThat(s.getJSONArray("args").getLong(0)).isEqualTo(7)
		assertThat(s.getJSONArray("cut_args").getInt(0)).isEqualTo(1)
		assertThat(call("get_recorded_statements").getJSONArray("recorded").length()).isEqualTo(0)

		transaction = TransactionState()
		val app = pauseApp("insert into t values (3)")
		call("resume_statement", "record" to true)
		app.join(10_000)
		assertThat(call("get_recorded_statements").getJSONArray("recorded").length()).isEqualTo(1)
	}

	@Test
	fun aStatementIsPausedListedAndResumed() {
		val set = call("set_breakpoint", "sql_pattern" to "INSERT into")
		assertThat(set.isNull("auto_resume_seconds")).isTrue()
		val app = pauseApp("insert into t values (?, ?, ?, ?, ?, ?)", 1, 2.0, "x", null, byteArrayOf(1, 2), true)
		now += 250

		val listed = call("list_breakpoints")
		assertThat(listed.getJSONArray("breakpoints").getJSONObject(0).getString("sql_pattern")).isEqualTo("INSERT into")
		val s = listed.getJSONArray("paused").getJSONObject(0)
		assertThat(s.getLong("breakpoint_id")).isEqualTo(set.getLong("id"))
		assertThat(s.getString("database")).isEqualTo("/data/a.db")
		assertThat(s.getString("sql")).isEqualTo("insert into t values (?, ?, ?, ?, ?, ?)")
		assertThat(s.getString("storage_classes")).isEqualTo("irtnbi")
		assertThat(s.getJSONArray("args").getLong(0)).isEqualTo(1)
		assertThat(s.getJSONArray("args").getString(2)).isEqualTo("x")
		assertThat(s.getJSONArray("args").isNull(3)).isTrue()
		assertThat(s.getJSONArray("args").getJSONObject(4).getString("hex")).isEqualTo("0102")
		assertThat(s.getJSONArray("args").getLong(5)).isEqualTo(1)
		assertThat(s.getInt("arg_count")).isEqualTo(6)
		assertThat(s.getJSONArray("cut_args").length()).isEqualTo(0)
		assertThat(s.getBoolean("main_thread")).isTrue()
		assertThat(s.getLong("paused_ms")).isEqualTo(250)

		assertThat(call("resume_statement", "id" to s.getLong("id")).getInt("resumed")).isEqualTo(1)
		app.join(10_000)
		assertThat(app.isAlive).isFalse()
		assertThat(paused().length()).isEqualTo(0)
		assertThat(error("resume_statement", "id" to s.getLong("id"))).contains("is not paused")
	}

	@Test
	fun aBreakpointOnATableSaysWhatItMatched() {
		val set = call("set_breakpoint", "table_pattern" to "LOG", "table_verbs" to JSONArray(listOf("insert", "update")))
		assertThat(set.isNull("sql_pattern")).isTrue()
		assertThat(set.getString("table_pattern")).isEqualTo("LOG")
		assertThat(set.getJSONArray("table_verbs").toString()).isEqualTo("""["insert","update"]""")
		pauseApp("DELETE FROM user")

		val matched = paused().getJSONObject(0).getJSONObject("matched_table")

		assertThat(matched.getString("table")).isEqualTo("log")
		assertThat(matched.getString("verb")).isEqualTo("insert")
		assertThat(matched.getString("within")).isEqualTo("on_delete")
	}

	@Test
	fun aBreakpointOnAVerbAloneMatchesAnyTable() {
		assertThat(call("set_breakpoint", "table_verbs" to JSONArray(listOf("delete"))).isNull("table_pattern")).isTrue()
		pauseApp("DELETE FROM user")

		val matched = paused().getJSONObject(0).getJSONObject("matched_table")

		assertThat(matched.getString("table")).isEqualTo("user")
		assertThat(matched.isNull("within")).isTrue()
	}

	@Test
	fun aBreakpointOnAColumnSaysWhatItMatched() {
		val set = call("set_breakpoint", "table_pattern" to "user", "column_pattern" to "ID")
		assertThat(set.getString("column_pattern")).isEqualTo("ID")
		assertThat(set.getJSONArray("table_verbs").toString()).isEqualTo("""["read","update"]""")
		assertThat(set.isNull("warning")).isTrue()
		pauseApp("DELETE FROM user WHERE id = 1")

		val matched = paused().getJSONObject(0).getJSONObject("matched_table")

		assertThat(matched.getString("verb")).isEqualTo("read")
		assertThat(matched.getString("column")).isEqualTo("id")
	}

	@Test
	fun aColumnTheTableDoesNotHaveIsRefusedAndAnUnknownTableIsOnlyAWarning() {
		val refused = error("set_breakpoint", "table_pattern" to "user", "column_pattern" to "nme")
		assertThat(refused).contains("Did you mean name?")
		assertThat(refused).endsWith("send (user) as table_pattern.")
		assertThat(breakpoints.list()).isEmpty()

		assertThat(call("set_breakpoint", "table_pattern" to "users").getString("warning")).contains("Did you mean user?")
		assertThat(breakpoints.list()).hasSize(1)
	}

	@Test
	fun aColumnGoesOnlyWithTheVerbsThatHaveOne() {
		for (verb in listOf("insert", "delete", "create", "drop", "alter")) {
			val verbs = JSONArray(listOf("read", verb))
			assertThat(error("set_breakpoint", "column_pattern" to "id", "table_verbs" to verbs)).contains("only with the verbs")
		}
		val set = call("set_breakpoint", "column_pattern" to "id", "table_verbs" to JSONArray(listOf("update")))
		assertThat(set.getJSONArray("table_verbs").toString()).isEqualTo("""["update"]""")
	}

	private fun failWith(
		vararg args: Pair<String, Any?>,
		sql: String = "INSERT",
	): Throwable {
		var thrown: Throwable? = null
		val app =
			thread(isDaemon = true) {
				thrown =
					runCatching {
						callback!!.before("/data/a.db", sql, null, 1L)
						callback!!.after(1L, outcome)
					}.exceptionOrNull()
			}
		while (breakpoints.paused().isEmpty()) Thread.sleep(2)
		val id = breakpoints.paused().single().id
		assertThat(call("fail_statement", "id" to id, *args).getLong("failed")).isEqualTo(id)
		app.join(10_000)
		return thrown!!
	}

	@Test
	fun aStatementFailsWithTheChosenErrorAndText() {
		call("set_breakpoint", "sql_pattern" to "insert")

		val own = failWith("error" to "constraint_unique", "message" to "UNIQUE constraint failed: t.a")
		val standard = failWith("error" to "busy")

		assertThat(own).isInstanceOf(SQLiteConstraintException::class.java)
		assertThat(own).hasMessageThat().isEqualTo("UNIQUE constraint failed: t.a (code 2067)")
		assertThat(standard).isInstanceOf(SQLiteDatabaseLockedException::class.java)
		assertThat(standard).hasMessageThat().isEqualTo("database is locked (code 5)")
	}

	@Test
	fun aRefusedFailureLeavesTheStatementPaused() {
		call("set_breakpoint", "sql_pattern" to "select")
		pauseApp("SELECT 1")
		val id = breakpoints.paused().single().id

		assertThat(error("fail_statement", "id" to id)).contains("error is required")
		assertThat(error("fail_statement", "error" to "busy")).contains("id is required")
		assertThat(error("fail_statement", "id" to id, "error" to "busy", "message" to "x".repeat(1001))).contains("1000")
		for (name in listOf("corrupt", "notadb", "BUSY")) {
			assertThat(error("fail_statement", "id" to id, "error" to name)).contains("no error $name")
		}
		assertThat(error("fail_statement", "id" to id + 1, "error" to "busy")).contains("is not paused")

		assertThat(breakpoints.paused().single().id).isEqualTo(id)
	}

	@Test
	fun longTextAndBlobsAreCutAndSaySo() {
		call("set_breakpoint", "sql_pattern" to "select")
		pauseApp("SELECT " + "x".repeat(5000), "ok", "y".repeat(5000), ByteArray(2000))

		val s = paused().getJSONObject(0)

		assertThat(s.getString("sql")).hasLength(4096)
		assertThat(s.getBoolean("sql_truncated")).isTrue()
		assertThat(s.getJSONArray("cut_args").toString()).isEqualTo("[1,2]")
		assertThat(s.getJSONArray("args").getString(1)).hasLength(4096)
		assertThat(s.getJSONArray("args").getJSONObject(2).getInt("bytes")).isEqualTo(1024)
		assertThat(s.getJSONArray("args").getJSONObject(2).getBoolean("truncated")).isTrue()
	}

	@Test
	fun resumingWithoutAnIdResumesEveryStatement() {
		call("set_breakpoint", "sql_pattern" to "select")
		val apps = listOf(pauseApp("SELECT 1"), pauseApp("SELECT 2"))

		assertThat(call("resume_statement").getInt("resumed")).isEqualTo(2)

		apps.forEach { it.join(10_000) }
		assertThat(apps.none { it.isAlive }).isTrue()
	}

	@Test
	fun aRemovedBreakpointPausesNothingMore() {
		val id = call("set_breakpoint", "sql_pattern" to "select", "auto_resume_seconds" to 5).getLong("id")

		assertThat(call("remove_breakpoint", "id" to id).getLong("removed")).isEqualTo(id)

		assertThat(callback).isNull()
		assertThat(call("list_breakpoints").getJSONArray("breakpoints").length()).isEqualTo(0)
		assertThat(error("remove_breakpoint", "id" to id)).contains("no breakpoint $id")
	}

	@Test
	fun badArgumentsAreRefusedAndSetNothing() {
		assertThat(error("set_breakpoint")).contains("sql_pattern")
		assertThat(error("set_breakpoint", "sql_pattern" to "  ")).contains("blank")
		assertThat(error("set_breakpoint", "sql_pattern" to "limit (")).contains("not a valid regular expression")
		assertThat(error("set_breakpoint", "table_pattern" to "limit (")).contains("table_pattern is not a valid regular expression")
		assertThat(error("set_breakpoint", "table_verbs" to "read")).contains("must be an array")
		assertThat(error("set_breakpoint", "table_verbs" to JSONArray())).contains("empty")
		assertThat(error("set_breakpoint", "table_verbs" to JSONArray(listOf("select")))).contains("no verb select; use read, insert")
		assertThat(error("set_breakpoint", "sql_pattern" to "x", "auto_resume_seconds" to 0)).contains("between 1 and 3600")
		assertThat(error("set_breakpoint", "sql_pattern" to "x", "include_library_databases" to "yes")).contains("true or false")
		assertThat(error("remove_breakpoint")).contains("id is required")

		assertThat(breakpoints.list()).isEmpty()
		assertThat(callback).isNull()
	}

	@Test
	fun anAppWithAnOlderSqliteIsToldWhatToUpdate() {
		hookMissing = true

		assertThat(error("set_breakpoint", "sql_pattern" to "x")).contains("newer sqlite-android.aar")
	}

	@Test
	fun onlyListingAndExplainingAreReadOnlyAndFailingAbortingAndEditingAreDestructive() {
		val destructive =
			listOf(
				"fail_statement",
				"abort_transaction",
				"edit_statement_array",
				"edit_transaction",
				"set_statement_args",
				"undo_statement",
			)
		for (tool in tools.values) {
			assertThat(
				tool.readOnly,
			).isEqualTo(tool.name in listOf("list_breakpoints", "explain_statement", "query_statement_array", "query_transaction"))
			assertThat(
				tool.destructive,
			).isEqualTo(tool.name in destructive)
		}
	}

	@Test
	fun theLogHasNoSql() {
		call("set_breakpoint", "sql_pattern" to "secret")
		error("resume_statement", "id" to 9)

		assertThat(log).containsExactly("set_breakpoint: ok", "resume_statement: error").inOrder()
	}

	private fun restore(
		column: String,
		table: String = "user",
	) = breakpoints.restore(
		listOf(Breakpoint(3, null, TableCondition(Regex(table), TableCondition.COLUMN_VERBS, Regex(column)), null, false)),
	)

	private fun listed() = call("list_breakpoints").getJSONArray("breakpoints").getJSONObject(0)

	@Test
	fun aSavedBreakpointWhoseColumnIsGoneIsTurnedOffUntilADatabaseHasIt() {
		restore("nam")
		val open = engine.appConnections.toList()
		engine.appConnections.clear()
		assertThat(listed().getBoolean("enabled")).isTrue()

		engine.appConnections += open
		val off = listed()
		assertThat(off.getBoolean("enabled")).isFalse()
		assertThat(off.getString("off_reason"))
			.isEqualTo("Table user has no column that matches nam. Did you mean name? Its columns: id, name.")
		assertThat(callback).isNull()
		assertThat(error("enable_breakpoint", "id" to 3)).contains("Did you mean name?")

		userColumns = listOf("id", "nam")
		engine.appConnections += AppConnection(2, "/data/b.db", false, false, 0, 0)
		assertThat(listed().getBoolean("enabled")).isTrue()
		assertThat(callback).isNotNull()
	}

	@Test
	fun aSavedBreakpointIsCheckedOnceForTheSameDatabasesAndNotWhileAStatementWaits() {
		restore("name")
		assertThat(listed().isNull("warning")).isTrue()
		val reads = queries
		assertThat(reads).isGreaterThan(0)
		listed()
		assertThat(queries).isEqualTo(reads)

		call("set_breakpoint", "sql_pattern" to "delete")
		pauseApp("DELETE FROM user")
		engine.appConnections += AppConnection(2, "/data/b.db", false, false, 0, 0)
		listed()
		assertThat(queries).isEqualTo(reads)
	}

	@Test
	fun theWarningOfASavedBreakpointEndsOnceItsTableHasTheColumn() {
		restore("nam", table = "user.*")
		assertThat(listed().getString("warning")).contains("Did you mean name?")

		userColumns = listOf("id", "nam")
		assertThat(listed().isNull("warning")).isTrue()
	}

	@Test
	fun theWarningOfASavedBreakpointEndsWhenItPauses() {
		restore("name", table = "usr")
		assertThat(listed().getString("warning")).contains("Did you mean user?")

		accesses = listOf(TableAccess(TableVerb.UPDATE, "usr", "name", null))
		pauseApp("UPDATE usr SET name = 1")
		assertThat(paused().length()).isEqualTo(1)
		assertThat(listed().isNull("warning")).isTrue()
	}

	@Test
	fun aBreakpointIsTurnedOffAndOn() {
		val id = call("set_breakpoint", "sql_pattern" to "delete").getLong("id")
		val off = call("enable_breakpoint", "id" to id, "enabled" to false)
		assertThat(off.getBoolean("enabled")).isFalse()
		assertThat(off.isNull("off_reason")).isTrue()
		assertThat(callback).isNull()

		assertThat(call("enable_breakpoint", "id" to id).getBoolean("enabled")).isTrue()
		pauseApp("DELETE FROM user")
		assertThat(paused().length()).isEqualTo(1)
		assertThat(error("enable_breakpoint", "id" to 99)).contains("There is no breakpoint 99")
	}

	@Test
	fun aToolCallIsTheClientASavedBreakpointWaitsFor() {
		breakpoints.restore(listOf(Breakpoint(1, Regex("DELETE"), null, null, false)))
		call("list_breakpoints")
		pauseApp("DELETE FROM user")
		assertThat(paused().length()).isEqualTo(1)
	}

	@Test
	fun aBreakpointThatCouldNotBeSavedSaysSo() {
		assertThat(call("set_breakpoint", "sql_pattern" to "a").getBoolean("saved")).isTrue()
		diskFull = true
		assertThat(call("set_breakpoint", "sql_pattern" to "b").getBoolean("saved")).isFalse()
	}

	@Test
	fun theItemsLeftOfAnArrayCanBeEdited() {
		val rows = List(3) { StatementArray.Row(it, listOf(it.toLong()), it + 1) }
		array = StatementArray(3, 1, rows, store = { _, _ -> })
		columns = listOf(ParameterColumn("foo", "id"))
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val id = paused().getJSONObject(0).getLong("id")
		assertThat(error("edit_statement_array", "id" to id)).contains("Give sql")
		val filled = mutableListOf<Any?>()
		engine.executeAnswer = { _, sql, args ->
			if (sql.startsWith("INSERT INTO array")) filled.addAll(args)
			ExecuteResult(if (sql == "DELETE") 1 else 0, null)
		}
		engine.answer = { _, _, _, _ -> QueryResult(listOf("i", "id"), listOf(listOf(2L, 20L)), 0, false) }
		val edited = call("edit_statement_array", "id" to id, "sql" to "DELETE")
		assertWithMessage("only those not stored yet").that(filled).containsExactly(1L, 1L, 2L, 2L).inOrder()
		assertThat(edited.getLong("changed_items")).isEqualTo(1)
		assertThat(edited.getJSONArray("args").toString()).isEqualTo("[20]")
		assertThat(edited.getJSONObject("array").toString())
			.isEqualTo("""{"from":"Room","size":2,"index":1,"rows":2,"editable":true,"edited":true,"columns":["id"]}""")

		engine.answer = { _, _, _, _ -> QueryResult(listOf("i", "id"), emptyList(), 0, false) }
		val none = call("edit_statement_array", "id" to id, "sql" to "DELETE").getJSONObject("array")
		assertThat(none.isNull("index")).isTrue()
		assertThat(none.getBoolean("editable")).isTrue()
		assertThat(error("resume_statement", "id" to id, "stop_after" to true)).contains("No item is left")

		engine.answer = { _, _, _, _ -> QueryResult(listOf("i"), List(StatementArray.MAX_ROWS + 1) { listOf(0L) }, 0, false) }
		assertThat(error("edit_statement_array", "id" to id, "sql" to "INSERT")).contains("too large")
		engine.executeAnswer = { _, _, _ -> throw DebugEngineException(1, "no such column: x") }
		assertThat(error("edit_statement_array", "id" to id, "sql" to "INSERT")).isEqualTo("no such column: x")
		val reset = call("edit_statement_array", "id" to id, "reset" to true)
		assertThat(reset.getJSONObject("array").getBoolean("edited")).isFalse()
		assertThat(reset.getJSONArray("args").toString()).isEqualTo("[1]")
	}

	@Test
	fun theArrayOfAContentProviderHasItsOwnColumnsAndRules() {
		val rows = List(3) { StatementArray.Row(it, listOf("insert", "content://a", "v$it"), it + 1) }
		val origin = StatementArray.Origin("applyBatch", listOf("operation", "uri", "name"), StatementArray.Rules.VALUES)
		array = StatementArray(3, 0, rows, store = { _, _ -> }, origin = origin)
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val s = paused().getJSONObject(0)
		assertThat(s.getJSONObject("array").toString()).isEqualTo(
			"""{"from":"applyBatch","size":3,"index":0,"rows":3,"editable":true,"edited":false,"columns":["operation","uri","name"]}""",
		)
		val id = s.getLong("id")
		val filled = mutableListOf<Any?>()
		engine.executeAnswer = { _, sql, args ->
			if (sql.startsWith("INSERT INTO array")) filled.addAll(args)
			ExecuteResult(1, null)
		}

		fun becomes(vararg edited: List<Any?>) {
			engine.answer = { _, _, _, _ -> QueryResult(listOf("i", "operation", "uri", "name"), edited.toList(), 0, false) }
		}
		becomes(listOf(1L, "insert", "content://a", "v1"))
		assertThat(error("edit_statement_array", "id" to id, "sql" to "DELETE")).contains("cannot be added, removed or reordered")
		assertWithMessage("not the paused one").that(filled.take(1)).containsExactly(1L)
		becomes(listOf(1L, "insert", "content://a", "x"), listOf(2L, "insert", "content://a", "v2"))
		val edited = call("edit_statement_array", "id" to id, "sql" to "UPDATE")
		assertThat(edited.getJSONObject("array").getBoolean("edited")).isTrue()
		assertThat(edited.getJSONObject("array").getInt("size")).isEqualTo(3)
		assertWithMessage("the statement stays").that(edited.getJSONArray("args").toString()).isEqualTo("[1]")
		call("set_statement_args", "id" to id, "edits" to JSONArray("""[{"index":0,"value":5}]"""))
		assertThat(paused().getJSONObject(0).getJSONArray("args").toString()).isEqualTo("[5]")

		call("resume_statement", "id" to id)
		array = StatementArray(3, null, rows, origin = origin)
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val next = paused().getJSONObject(0).getLong("id")
		assertThat(error("edit_statement_array", "id" to next, "sql" to "DELETE")).contains("is not known")

		call("resume_statement", "id" to next)
		call("set_breakpoint", "sql_pattern" to "commit")
		pauseApp("COMMIT;")
		val commit = paused().getJSONObject(0).getLong("id")
		assertThat(error("edit_statement_array", "id" to commit, "sql" to "DELETE")).contains("edit_transaction changes the stored rows")
	}

	@Test
	fun anArrayThatCannotBeEditedSaysWhy() {
		array = StatementArray(1, 0, listOf(StatementArray.Row(0, listOf(1L))))
		call("set_breakpoint", "sql_pattern" to "foo")
		pauseApp("INSERT INTO foo VALUES(?)", 1L)
		val id = paused().getJSONObject(0).getLong("id")
		assertThat(error("edit_statement_array", "id" to id, "sql" to "DELETE FROM array")).contains("@Upsert")
		assertThat(error("edit_statement_array", "id" to 99, "sql" to "DELETE FROM array")).contains("not paused")
	}
}
