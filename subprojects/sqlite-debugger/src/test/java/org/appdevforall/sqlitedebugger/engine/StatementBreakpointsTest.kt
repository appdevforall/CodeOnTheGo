package org.appdevforall.sqlitedebugger.engine

import android.database.sqlite.SQLiteAbortException
import android.database.sqlite.SQLiteConstraintException
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class StatementBreakpointsTest {
	private class FakeHook : StatementHook {
		@Volatile var callback: StatementCallback? = null

		override fun install(callback: StatementCallback?) {
			this.callback = callback
		}

		/** What the app does: a statement runs once the hook, if any, returns. */
		fun run(
			sql: String,
			vararg args: Any?,
			database: String = "/data/a.db",
		) {
			val own = arrayOf(*args)
			appArgs = own
			ranWith = callback?.before(database, sql, own, SQLITE3) ?: own
			running()
			callback?.after(SQLITE3, outcome)
		}

		/** What happens while a statement runs. */
		@Volatile var running: () -> Unit = {}

		/** What a statement that ran ends with. */
		@Volatile var outcome = StatementOutcome(null, 0, null)

		/** The values of the last statement that ran. */
		@Volatile var ranWith: Array<out Any?>? = null

		/** The app's own array for that statement. */
		@Volatile var appArgs: Array<out Any?>? = null
	}

	private class FakeLocks : AppLocks {
		@Volatile var state = TransactionState()

		@Volatile var broken = false
		val calls = CopyOnWriteArrayList<String>()

		override fun transaction(sqlite3: Long): TransactionState {
			if (broken) throw UnsatisfiedLinkError()
			return state
		}

		override fun pauseWithLocks(begins: Boolean) {
			calls += "pause $begins"
		}

		override fun waitOutPauses(
			sqlite3: Long,
			on: Boolean,
		) {
			if (broken) throw UnsatisfiedLinkError()
			check(sqlite3 == SQLITE3)
			calls += "wait $on"
		}

		@Volatile var waitedOut = 0L

		override fun waitedOutMs(sqlite3: Long) = waitedOut

		override fun abortTransaction(sqlite3: Long) {
			calls += "abort"
			state = TransactionState(open = true)
		}

		override fun endAbortedTransaction(sqlite3: Long) {
			calls += "end"
			state = TransactionState()
		}

		@Volatile var running = false

		override fun running(sqlite3: Long) = running

		@Volatile var undoable = true
		val tracked = CopyOnWriteArrayList<Boolean>()

		@Volatile var saveError: DebugEngineException? = null

		override fun trackChanges(
			sqlite3: Long,
			on: Boolean,
		) {
			if (broken) throw UnsatisfiedLinkError()
			tracked += on
		}

		override fun beginUndo(
			sqlite3: Long,
			sql: String,
		): Boolean {
			calls += "undo begins"
			return undoable
		}

		override fun endUndo(
			sqlite3: Long,
			undo: Boolean,
		) {
			calls += if (undo) "undone" else "kept"
			saveError?.let { throw it }
		}
	}

	private class FakeTransactionSql : TransactionSql {
		/** Runs on the paused thread. */
		@Volatile var block: () -> Unit = {}
		val calls = CopyOnWriteArrayList<String>()
		val interrupted = CopyOnWriteArrayList<Long>()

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
			check(sqlite3 == SQLITE3)
			calls += "${Thread.currentThread().name}: $sql $args $offset $writes"
			block()
			return TransactionResult(QueryResult(listOf("a"), listOf(listOf(1L)), 0, false), 2, 3, 4)
		}

		/** The first call comes too early. */
		override fun interrupt(sqlite3: Long): Boolean {
			interrupted += sqlite3
			return interrupted.size > 1
		}
	}

	private companion object {
		val LIMITS = QueryLimits(10, 10, 10, 10)
		const val SQLITE3 = 42L
		val WRITING = TransactionState(open = true, locks = true, writes = true)
		val PLAN = listOf(PlanStep(2, 0, "SCAN foo"))
	}

	private class FakeExpressionSql : ExpressionSql {
		val calls = CopyOnWriteArrayList<List<Any?>>()

		/** Of the values. */
		@Volatile var answer: (List<Any?>) -> Boolean = { true }

		override fun evaluate(
			sqlite3: Long,
			sql: String,
			args: List<Any?>,
		): Boolean {
			check(sqlite3 == SQLITE3)
			calls += args
			return answer(args)
		}

		val interrupts = AtomicInteger()

		override fun interrupter(sqlite3: Long): () -> Unit = { interrupts.incrementAndGet() }

		override fun columnType(
			sqlite3: Long,
			table: String,
			column: String,
		) = if (table == "bar" && column == "price") "REAL" else null
	}

	private val expressions = FakeExpressionSql()

	private class FakeJavaScript : JavaScript {
		val calls = mutableListOf<Pair<List<Any?>, Map<String, Any?>>>()
		var answer: () -> Boolean = { true }

		override fun check(source: String): String? = null

		override fun evaluate(
			source: String,
			args: List<Any?>,
			values: Map<String, Any?>,
			host: JavaScriptHost,
			limitMs: Int,
			run: Long,
		): Boolean {
			calls += args to values
			limits += limitMs
			return script?.invoke(host) ?: answer()
		}

		val limits = mutableListOf<Int>()
		var script: ((JavaScriptHost) -> Boolean)? = null
		val stopped = CopyOnWriteArrayList<Long>()

		override fun stop(run: Long) {
			stopped += run
		}
	}

	private class FakeMessages : SqliteMessages {
		var kept = mutableListOf<String>()
		val keeps = CopyOnWriteArrayList<Boolean>()

		override fun keep(on: Boolean) {
			keeps += on
		}

		override fun take() = kept.also { kept = mutableListOf() }
	}

	private val messages = FakeMessages()
	private val javaScript = FakeJavaScript()
	private val locks = FakeLocks()
	private val transactionSql = FakeTransactionSql()
	private val hook = FakeHook()
	private val asked = CopyOnWriteArrayList<String>()
	private val copy = "INSERT INTO bar SELECT a FROM foo_1"
	private val update = "UPDATE bar SET name = 1 WHERE id = 2"
	private val accesses =
		mapOf(
			copy to listOf(TableAccess(TableVerb.INSERT, "bar", null, null), TableAccess(TableVerb.READ, "foo_1", null, null)),
			"SELECT 1" to emptyList(),
			update to
				listOf(
					TableAccess(TableVerb.READ, "bar", null, null),
					TableAccess(TableVerb.READ, "bar", "id", null),
					TableAccess(TableVerb.UPDATE, "bar", "Name", "tr"),
				),
		)
	private val logged = CopyOnWriteArrayList<Throwable?>()
	private val stranded = CopyOnWriteArrayList<Boolean>()
	private var prepared = 0
	private val listener =
		object : StrandedListener {
			override fun prepare() {
				prepared++
			}

			override fun onStranded(stranded: Boolean) {
				this@StatementBreakpointsTest.stranded += stranded
			}
		}
	private var changed: (String) -> Long? = { null }
	private val breakpoints =
		StatementBreakpoints(
			hook,
			tableAccess = { sqlite3, sql ->
				asked += sql
				check(sqlite3 == 42L)
				accesses.getValue(sql)
			},
			changedRows = { sqlite3, sql ->
				check(sqlite3 == 42L)
				changed(sql)
			},
			parameterColumns = { sqlite3, sql, count ->
				check(sqlite3 == 42L)
				columnsAsked += sql to count
				parameterColumns()
			},
			explainStatement = { sqlite3, sql ->
				check(sqlite3 == 42L)
				explained += sql to Thread.currentThread().name
				explainStatement()
			},
			onMainThread = { false },
			clock = { 7 },
			log = { _, t -> logged += t },
			strandedListener = listener,
			save = {
				if (diskFull) throw IOException("full")
				synchronized(saves) { saves += it }
			},
			clientWaitMs = 200,
			locks = locks,
			transactionSql = transactionSql,
			expressions = expressions,
			javaScript = javaScript,
			messages = messages,
		)
	private val columnsAsked = CopyOnWriteArrayList<Pair<String, Int>>()
	private var parameterColumns: () -> List<ParameterColumn?> = { emptyList() }
	private val explained = CopyOnWriteArrayList<Pair<String, String>>()
	private var explainStatement: () -> StatementExplanation = { StatementExplanation("tree", PLAN, null) }
	private var diskFull = false
	private val saves = mutableListOf<List<Breakpoint>>()

	@After
	fun resumeLeftovers() {
		breakpoints.resumeAll()
	}

	private fun regex(text: String) = Regex(text, RegexOption.IGNORE_CASE)

	private fun onAppThread(block: () -> Unit) = thread(name = "app", isDaemon = true, block = block)

	private fun awaitPaused(count: Int = 1): List<PausedStatement> {
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (breakpoints.paused().size < count) {
			check(System.nanoTime() < end) { "only ${breakpoints.paused().size} of $count statements paused" }
			Thread.sleep(2)
		}
		return breakpoints.paused()
	}

	private fun Thread.finishes(): Boolean {
		join(10_000)
		return !isAlive
	}

	@Test
	fun aMatchingStatementWaitsUntilItIsResumed() {
		val breakpoint = breakpoints.add(regex("limit [12][0-9];"))
		val app = onAppThread { hook.run("SELECT * FROM foo LIMIT 18;", 1L, null) }

		val paused = awaitPaused().single()
		assertThat(paused.breakpointId).isEqualTo(breakpoint.id)
		assertThat(paused.database).isEqualTo("/data/a.db")
		assertThat(paused.sql).isEqualTo("SELECT * FROM foo LIMIT 18;")
		assertThat(paused.args).containsExactly(1L, null).inOrder()
		assertThat(paused.threadName).isEqualTo("app")
		assertThat(paused.pausedAtMs).isEqualTo(7)
		app.join(50)
		assertThat(app.isAlive).isTrue()

		assertThat(breakpoints.resume(paused.id)).isTrue()

		assertThat(app.finishes()).isTrue()
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(breakpoints.resume(paused.id)).isFalse()
	}

	@Test
	fun anExpressionDecidesWhichValuesPause() {
		parameterColumns = { listOf(ParameterColumn("bar", "id"), ParameterColumn("bar", "price")) }
		expressions.answer = { (it[0] as Double) > 100 }
		val breakpoint = breakpoints.add(regex("insert"), expression = StatementExpression.parse(":PRICE > 100"))
		val app =
			onAppThread {
				hook.run("SELECT 1", 1L, "150.0")
				hook.run(copy, 1L, "99.5")
				hook.run(copy, 1L, "100.5")
			}

		val paused = awaitPaused().single()
		assertThat(paused.args).containsExactly(1L, "100.5").inOrder()
		assertThat(paused.breakpointId).isEqualTo(breakpoint.id)
		assertThat(paused.access).isNull()
		// The other conditions come first.
		assertThat(expressions.calls).containsExactly(listOf(99.5), listOf(100.5)).inOrder()
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()
		assertThat(breakpoints.expressionError(breakpoint.id)).isNull()
	}

	@Test
	fun javaScriptGetsTheValuesAndTheColumns() {
		parameterColumns = { listOf(ParameterColumn("bar", "ID"), ParameterColumn("bar", "price"), null, ParameterColumn("bar", "price")) }
		expressions.answer = { it[0] == 1L }
		breakpoints.add(expression = StatementExpression.parse("?1 = 1"), javaScript = JavaScriptCondition("values.price > 100"))
		val app =
			onAppThread {
				hook.run(copy, 2, "99.5", true, "1")
				hook.run(copy, 1, "100.5", true, "1")
			}
		val paused = awaitPaused().single()
		// Both must be true, so the first statement does not get as far.
		assertThat(javaScript.calls).containsExactly(listOf(1L, "100.5", 1L, "1") to mapOf("id" to 1L, "price" to 100.5))
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()

		javaScript.calls.clear()
		javaScript.answer = { false }
		breakpoints.list().forEach { breakpoints.remove(it.id) }
		breakpoints.add(javaScript = JavaScriptCondition("args[0] > 5"), conditionLimitMs = 70)
		parameterColumns = { throw AssertionError("not needed") }
		assertThat(onAppThread { hook.run(copy, 1L) }.finishes()).isTrue()
		assertThat(javaScript.calls).containsExactly(listOf(1L) to emptyMap<String, Any?>())
		assertThat(javaScript.limits).containsExactly(1000, 70).inOrder()
	}

	@Test
	fun aScriptSeesTheStatementAndCanQueryAndLog() {
		val seen = mutableListOf<Any?>()
		val id = breakpoints.add(javaScript = JavaScriptCondition("1")).id
		javaScript.script = { host ->
			fun ask(
				name: String,
				vararg args: Any?,
			) = host.call(name, arrayOf(*args))
			seen.add(ask("statement", "sql"))
			seen.add(ask("statement", "database"))
			seen.add(ask("statement", "thread"))
			seen.add(ask("statement", "mainThread"))
			seen.add((ask("statement", "tables") as Array<*>).map { (it as Array<*>).toList() })
			seen.add((ask("statement", "transaction") as Array<*>).toList())
			val (names, rows) = ask("query", "SELECT ?", true) as Array<*>
			seen.add((names as Array<*>).toList() to (rows as Array<*>).map { (it as Array<*>).toList() })
			repeat(60) { ask("log", "line $it") }
			seen.add(assertThrows(IllegalArgumentException::class.java) { ask("foo") }.message)
			false
		}
		assertThat(onAppThread { hook.run(update, 1L) }.finishes()).isTrue()
		assertThat(breakpoints.expressionError(id)).isNull()
		assertThat(seen)
			.containsExactly(
				update,
				"/data/a.db",
				"app",
				false,
				listOf(listOf("READ", "bar", null), listOf("READ", "bar", "id"), listOf("UPDATE", "bar", "Name")),
				listOf(false, false),
				listOf("a") to listOf(listOf(1L)),
				"no function foo",
			).inOrder()
		assertThat(transactionSql.calls).containsExactly("app: SELECT ? [1] 0 false")
		assertThat(breakpoints.scriptLog(id)).hasSize(50)
		assertThat(breakpoints.scriptLog(id).last()).isEqualTo("line 59")
		breakpoints.remove(id)
		assertThat(breakpoints.scriptLog(id)).isEmpty()
	}

	@Test
	fun aScriptThatWaitsForAQueryIsStopped() {
		val id = breakpoints.add(javaScript = JavaScriptCondition("1"), conditionLimitMs = 100).id
		transactionSql.block = { Thread.sleep(60_000) }
		javaScript.script = { it.call("query", arrayOf("SELECT 1")) != null }
		assertThat(onAppThread { hook.run(copy, 1L) }.finishes()).isTrue()
		assertThat(javaScript.stopped).isNotEmpty()
		// The query itself: an interrupt of the thread does not reach SQLite.
		assertThat(expressions.interrupts.get()).isGreaterThan(0)
		assertThat(breakpoints.list().single { it.id == id }.offReason).contains("100 ms")
	}

	@Test
	fun theCallersOfAStatementAreWithoutTheDebugger() {
		fun frame(
			name: String,
			line: Int = 1,
		) = StackTraceElement(name, "f", null, line)
		val trace =
			arrayOf(
				frame("org.appdevforall.sqlitedebugger.engine.StatementBreakpoints"),
				frame("io.requery.android.database.sqlite.SQLiteSession"),
				frame("x.Dao", 5),
				frame("io.requery.android.database.sqlite.SQLiteDatabase"),
				frame("java.lang.Thread", -2),
			)
		assertThat(callersOf(trace).map { (it as Array<*>).toList() })
			.containsExactly(
				listOf("x.Dao", "f", null, 5L),
				listOf("io.requery.android.database.sqlite.SQLiteDatabase", "f", null, 1L),
				listOf("java.lang.Thread", "f", null, null),
			).inOrder()
	}

	@Test
	fun oneScriptRunsAtATimeAndNobodyWaitsForEver() {
		val entered = CountDownLatch(1)
		val leave = CountDownLatch(1)
		val first =
			onAppThread {
				QuickJs.exclusively(0, { true }) {
					entered.countDown()
					leave.await()
				}
			}
		entered.await()
		val error = assertThrows(IllegalStateException::class.java) { QuickJs.exclusively(100, { true }) { throw AssertionError("ran") } }
		assertThat(error).hasMessageThat().contains("still running after 100 ms")
		assertThrows(ConditionStoppedException::class.java) { QuickJs.exclusively(0, { false }) { throw AssertionError("ran") } }
		leave.countDown()
		assertThat(first.finishes()).isTrue()
		assertThat(QuickJs.exclusively(100, { true }) { 5 }).isEqualTo(5)
	}

	@Test
	fun aConditionThatDoesNotEndTurnsItsBreakpointOff() {
		javaScript.answer = { throw ConditionTooSlowException(1000) }
		val id = breakpoints.add(javaScript = JavaScriptCondition("(() => { for (;;); })()")).id
		val app =
			onAppThread {
				hook.run(copy, 1L)
				hook.run(copy, 2L)
			}
		assertThat(app.finishes()).isTrue()
		assertThat(javaScript.calls).hasSize(1)
		val off = breakpoints.list().single()
		assertThat(off.active).isFalse()
		assertThat(off.offReason).contains("did not end within 1000 ms")
		// Or the next start of the app would wait for it again.
		val deadline = System.nanoTime() + 10_000_000_000
		while (synchronized(saves) { saves.size } < 2 && System.nanoTime() < deadline) Thread.sleep(5)
		assertThat(synchronized(saves) { saves.last() }.single().enabled).isFalse()
		// Checking a restored breakpoint's names does this.
		breakpoints.setOffReason(id, null)
		assertThat(breakpoints.list().single().active).isFalse()
		breakpoints.setEnabled(id, true)
		assertThat(breakpoints.list().single().active).isTrue()
	}

	@Test
	fun aConditionThatNeverEndsIsSavedAsOffWhileItRuns() {
		val goOn = CountDownLatch(1)
		expressions.answer = {
			while (goOn.count > 0) Thread.onSpinWait()
			true
		}
		val id = breakpoints.add(expression = StatementExpression.parse("f(?1)"), conditionLimitMs = 50).id
		val app = onAppThread { hook.run(copy, 1L) }
		val deadline = System.nanoTime() + 10_000_000_000
		while (synchronized(saves) { saves.last() }.single().enabled && System.nanoTime() < deadline) Thread.sleep(5)
		// The user has to restart the app, which must not hang again.
		assertThat(synchronized(saves) { saves.last() }.single().enabled).isFalse()
		assertThat(breakpoints.list().single().offReason).contains("did not end within 50 ms")
		assertThat(breakpoints.runningCondition(id)).isNotNull()
		// The user's newer choice stays when the old run ends.
		breakpoints.setEnabled(id, true)
		assertThat(expressions.interrupts.get()).isGreaterThan(0)
		goOn.countDown()
		assertThat(app.finishes()).isTrue()
		assertThat(breakpoints.runningCondition(id)).isNull()
		assertThat(breakpoints.list().single().active).isTrue()
	}

	@Test
	fun turningABreakpointOffEndsItsCondition() {
		for (remove in listOf(false, true)) {
			expressions.answer = {
				Thread.sleep(60_000)
				true
			}
			val id = breakpoints.add(expression = StatementExpression.parse("f(?1)"), conditionLimitMs = 0).id
			val app = onAppThread { hook.run(copy, 1L) }
			val deadline = System.nanoTime() + 10_000_000_000
			while (breakpoints.runningCondition(id) == null && System.nanoTime() < deadline) Thread.sleep(5)
			if (remove) breakpoints.remove(id) else breakpoints.setEnabled(id, false)
			assertThat(app.finishes()).isTrue()
			assertThat(breakpoints.expressionError(id)).isNull()
			assertThat(breakpoints.list().mapNotNull { it.offReason }).isEmpty()
		}
	}

	@Test
	fun aStatementWithoutTheValueOfAnExpressionDoesNotPause() {
		parameterColumns = { listOf(ParameterColumn("bar", "id")) }
		breakpoints.add(expression = StatementExpression.parse(":price IS NULL"))
		breakpoints.add(expression = StatementExpression.parse("?2 IS NULL"))
		breakpoints.add(onlyIfFailed = true, expression = StatementExpression.parse("1"))

		val app =
			onAppThread {
				hook.run(copy, 1L)
				hook.run(copy)
				// SQLite could not compile it, so its values are not known.
				hook.callback!!.notCompiled("/data/a.db", copy, SQLITE3, "no such table: bar")
			}

		assertThat(app.finishes()).isTrue()
		assertThat(expressions.calls).containsExactly(emptyList<Any?>(), emptyList<Any?>())
		assertThat(breakpoints.expressionError(1)).isNull()
	}

	@Test
	fun anExpressionThatFailsPausesNothingAndSaysWhy() {
		expressions.answer = { throw DebugEngineException(1, "no such function: f") }
		val id = breakpoints.add(expression = StatementExpression.parse("f(?1)")).id
		val byColumn = breakpoints.add(expression = StatementExpression.parse(":price > 1")).id
		val script = breakpoints.add(javaScript = JavaScriptCondition("values.price > 1")).id

		val app = onAppThread { repeat(3) { hook.run(copy, 1L) } }

		assertThat(app.finishes()).isTrue()
		assertThat(breakpoints.expressionError(id)).isEqualTo("no such function: f")
		// An older SQLite cannot name the columns.
		assertThat(breakpoints.expressionError(byColumn)).contains("not known")
		assertThat(breakpoints.expressionError(script)).contains("use args[0]")
		assertThat(logged).hasSize(3)
		breakpoints.setEnabled(id, true)
		assertThat(breakpoints.expressionError(id)).isNull()
		breakpoints.remove(byColumn)
		assertThat(breakpoints.expressionError(byColumn)).isNull()
	}

	@Test
	fun aStatementThatAnExpressionRunsInTheAppsFunctionDoesNotPause() {
		breakpoints.add(regex("insert"), expression = StatementExpression.parse("f(?1)"))
		expressions.answer = {
			hook.run(copy, 2L)
			false
		}

		val app = onAppThread { hook.run(copy, 1L) }

		assertThat(app.finishes()).isTrue()
		assertThat(expressions.calls).hasSize(1)
	}

	@Test
	fun anExpressionGoesWithStoppingAfterwardsAndAtCommit() {
		expressions.answer = { it[0] == 5L }
		breakpoints.add(rows = 1L..9L, expression = StatementExpression.parse("?1 = 5"))
		hook.outcome = StatementOutcome(ResultKind.ROWS, 3, null)
		val app =
			onAppThread {
				hook.run("SELECT 1", 4L)
				hook.run("SELECT 1", 5L)
			}
		val paused = awaitPaused().single()
		assertThat(paused.args).containsExactly(5L)
		assertThat(paused.outcome).isNotNull()
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()
		breakpoints.list().forEach { breakpoints.remove(it.id) }

		breakpoints.add(regex("insert"), atCommit = true, expression = StatementExpression.parse("?1 = 5"))
		val stores =
			onAppThread {
				for (value in listOf(4L, 5L)) {
					hook.run("BEGIN EXCLUSIVE;")
					locks.state = WRITING
					hook.run(copy, value)
					hook.run("COMMIT;", database = "/data/$value.db")
					locks.state = TransactionState()
				}
			}
		assertThat(awaitPaused().single().database).isEqualTo("/data/5.db")
		breakpoints.resumeAll()
		assertThat(stores.finishes()).isTrue()
	}

	private fun runSql(
		id: Long,
		writes: Boolean = false,
		deadlineMs: Long = 10_000,
		onCancel: (() -> Unit) -> AutoCloseable = { AutoCloseable {} },
	) = breakpoints.runSql(id, "x", listOf(5L), null, 6, LIMITS, System.currentTimeMillis() + deadlineMs, writes, onCancel)

	/** What an app does that stores rows in its own loop. */
	private fun store(
		vararg statements: String,
		end: String = "COMMIT;",
	) {
		hook.run("BEGIN EXCLUSIVE;")
		locks.state = WRITING
		statements.forEach { hook.run(it) }
		hook.run(end)
		locks.state = TransactionState()
	}

	@Test
	fun aBreakpointAtCommitStopsOnceAtTheEndOfATransactionThatMetIt() {
		val breakpoint = breakpoints.add(table = TableCondition(regex("bar"), setOf(TableVerb.INSERT)), atCommit = true)
		val app = onAppThread { store(copy, copy, "SELECT 1") }

		val paused = awaitPaused().single()
		assertThat(paused.sql).isEqualTo("COMMIT;")
		assertThat(paused.breakpointId).isEqualTo(breakpoint.id)
		assertThat(paused.access).isEqualTo(TableAccess(TableVerb.INSERT, "bar", null, null))
		assertThat(asked).containsExactly(copy)
		assertThat(locks.tracked).containsExactly(true)
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()

		// none in it met it, it was rolled back, or there was none
		val others =
			onAppThread {
				store("SELECT 1")
				store(copy, end = "ROLLBACK;")
				store()
				hook.run(copy)
				hook.run("COMMIT;")
			}
		assertThat(others.finishes()).isTrue()
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(locks.tracked).containsExactly(true, true, true, true, false).inOrder()
	}

	@Test
	fun aBreakpointAtCommitNeedsATransactionThatBeganWithIt() {
		locks.state = WRITING
		breakpoints.add(regex("insert"), atCommit = true)

		val app =
			onAppThread {
				hook.run(copy)
				hook.run("COMMIT;")
			}

		assertThat(app.finishes()).isTrue()
		// the list of an earlier time with a breakpoint could still be there
		assertThat(locks.tracked).containsExactly(false)
	}

	@Test
	fun aBreakpointAtCommitThatWasRemovedOrIsOffDoesNotStop() {
		val gone = breakpoints.add(regex("insert"), atCommit = true)
		breakpoints.add(regex("nothing"))
		hook.running = { breakpoints.remove(gone.id) }

		val app = onAppThread { store(copy) }

		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aBreakpointAtCommitWorksBesideOneThatStopsEachStatement() {
		val each = breakpoints.add(regex("insert"))
		val end = breakpoints.add(regex("insert"), atCommit = true)
		val app = onAppThread { store(copy) }

		val first = awaitPaused().single()
		assertThat(first.breakpointId).isEqualTo(each.id)
		breakpoints.resume(first.id)
		val second = awaitPaused().single()
		assertThat(second.breakpointId).isEqualTo(end.id)
		breakpoints.resume(second.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun theUsersSqlRunsOnThePausedThreadAsOftenAsAsked() {
		breakpoints.add(regex("select"))
		// an SQL function of the app's
		transactionSql.block = { hook.run("SELECT 1") }
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id

		val result = runSql(id)!!
		runSql(id, writes = true)

		assertThat(result.changes).isEqualTo(2)
		assertThat(transactionSql.calls).containsExactly("app: x [5] 6 false", "app: x [5] 6 true").inOrder()
		assertThat(app.isAlive).isTrue()
		breakpoints.resume(id)
		assertThat(app.finishes()).isTrue()
		assertThat(runSql(id)).isNull()
	}

	@Test
	fun anErrorOfTheUsersSqlDoesNotReachTheApp() {
		breakpoints.add(regex("select"))
		transactionSql.block = { throw DebugEngineException(1, "no such table: y") }
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id

		assertThat(assertThrows(DebugEngineException::class.java) { runSql(id) }).hasMessageThat().contains("no such table: y")
		locks.running = true
		assertThat(assertThrows(DebugEngineException::class.java) { runSql(id) }).hasMessageThat().contains("another statement is running")

		breakpoints.resume(id)
		assertThat(app.finishes()).isTrue()
		assertThat(hook.ranWith).isNotNull()
		assertThat(transactionSql.calls).hasSize(1)
	}

	@Test
	fun aStatementResumedWhileTheUsersSqlRunsGoesOnAfterIt() {
		breakpoints.add(regex("select"))
		val go = CountDownLatch(1)
		transactionSql.block = { go.await() }
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id
		var result: TransactionResult? = null
		val first = thread { result = runSql(id) }
		while (transactionSql.calls.isEmpty()) Thread.sleep(2)

		assertThat(breakpoints.resume(id)).isTrue()
		app.join(50)
		assertThat(app.isAlive).isTrue()
		go.countDown()

		assertThat(first.finishes()).isTrue()
		assertThat(result).isNotNull()
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aCancelStopsAQueryButNotAWrite() {
		breakpoints.add(regex("select"))
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id
		val cancel = SynchronousQueue<() -> Unit>()
		val register = { action: () -> Unit ->
			cancel.put(action)
			AutoCloseable {}
		}
		transactionSql.block = { cancel.take()() }

		runSql(id, writes = true, onCancel = register)
		assertThat(transactionSql.interrupted).isEmpty()
		runSql(id, onCancel = register)
		assertThat(transactionSql.interrupted).containsExactly(SQLITE3, SQLITE3)

		breakpoints.resume(id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun theUsersSqlThatHasNotStartedWhenThePauseEndsDoesNotRun() {
		breakpoints.add(regex("select"), autoResumeMs = 100)
		transactionSql.block = { Thread.sleep(300) }
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id
		val first = thread { runSql(id) }
		while (transactionSql.calls.isEmpty()) Thread.sleep(2)

		assertThat(breakpoints.resume(id)).isTrue()

		assertThat(runSql(id)).isNull()
		assertThat(first.finishes()).isTrue()
		assertThat(app.finishes()).isTrue()
		assertThat(transactionSql.calls).hasSize(1)
	}

	@Test
	fun aTransactionThatTheUsersSqlEndsFailsInTheApp() {
		// a query can end it too
		breakpoints.add(regex("insert"), atCommit = true)
		transactionSql.block = {
			locks.state = TransactionState()
			throw DebugEngineException(13, "disk full")
		}
		var thrown: Throwable? = null
		val app = onAppThread { thrown = runCatching { store(copy) }.exceptionOrNull() }
		val id = awaitPaused().single().id

		val e = assertThrows(StatementBreakpoints.TransactionLostException::class.java) { runSql(id) }
		assertThat(e).hasMessageThat().contains("disk full")
		assertThat(
			breakpoints
				.paused()
				.single()
				.transaction.open,
		).isFalse()
		assertThrows(StatementBreakpoints.TransactionLostException::class.java) { runSql(id, writes = true) }
		assertThat(transactionSql.calls).hasSize(1)

		breakpoints.resume(id)
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isInstanceOf(SQLiteAbortException::class.java)
		assertThat(locks.calls).contains("abort")
	}

	@Test
	fun aStatementThatTheUsersQueryUndoesFailsInTheApp() {
		breakpoints.add(regex("insert"), rows = 0L..5L)
		changed = { 1 }
		hook.running = { locks.state = TransactionState(locks = true, writes = true) }
		transactionSql.block = {
			locks.state = TransactionState()
			throw DebugEngineException(13, "disk full")
		}
		var thrown: Throwable? = null
		val app = onAppThread { thrown = runCatching { hook.run(copy) }.exceptionOrNull() }
		val id = awaitPaused().single().id

		assertThrows(StatementBreakpoints.TransactionLostException::class.java) { runSql(id) }
		assertThat(breakpoints.paused().single().canUndo).isFalse()
		breakpoints.resume(id)

		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isInstanceOf(SQLiteAbortException::class.java)
		// no transaction for the app to end
		assertThat(locks.calls).doesNotContain("abort")
	}

	@Test
	fun otherBreakpointsDoNotTouchTheAppsUpdateHook() {
		breakpoints.add(regex("nothing"))

		val app = onAppThread { store(copy) }

		assertThat(app.finishes()).isTrue()
		assertThat(locks.tracked).doesNotContain(true)
	}

	@Test
	fun aLockThatTheUsersSqlTakesMakesOthersWait() {
		breakpoints.add(regex("select"))
		locks.state = TransactionState(open = true)
		transactionSql.block = { locks.state = WRITING }
		val app = onAppThread { hook.run("SELECT 1") }
		val id = awaitPaused().single().id
		assertThat(locks.calls).doesNotContain("pause true")

		runSql(id, writes = true)
		assertThat(breakpoints.paused().single().transaction).isEqualTo(WRITING)
		breakpoints.resume(id)

		assertThat(app.finishes()).isTrue()
		assertThat(locks.calls.filter { it.startsWith("pause") }).containsExactly("pause true", "pause false").inOrder()
	}

	@Test
	fun anEditedStatementRunsWithTheNewValuesOnce() {
		breakpoints.add(regex("update"))
		val sql = "UPDATE foo SET a = ?, b = ?, c = ? WHERE id = ?"
		var app = onAppThread { hook.run(sql, 1L, "b", null, 4L) }
		val id = awaitPaused().single().id

		assertThat(breakpoints.edit(id, mapOf(0 to 9L))!!.args).containsExactly(9L, "b", null, 4L).inOrder()
		val edited = breakpoints.edit(id, mapOf(1 to null, 2 to "c"))!!
		assertThat(edited.args).containsExactly(9L, null, "c", 4L).inOrder()
		assertThat(edited.editedArgs).containsExactly(0, 1, 2)
		assertThat(edited.sql).isEqualTo(sql)
		assertThat(edited.pausedAtMs).isEqualTo(7)
		assertThat(breakpoints.paused().single()).isSameInstanceAs(edited)
		assertThat(app.isAlive).isTrue()

		breakpoints.resume(id, record = true)
		assertThat(app.finishes()).isTrue()
		assertThat(hook.ranWith!!.toList()).containsExactly(9L, null, "c", 4L).inOrder()
		assertThat(hook.appArgs!!.toList()).containsExactly(1L, "b", null, 4L).inOrder()
		val recorded = breakpoints.recorded().statements.single()
		assertThat(recorded.args).containsExactly(9L, null, "c", 4L).inOrder()
		assertThat(recorded.editedArgs).containsExactly(0, 1, 2)
		assertThat(breakpoints.edit(id, mapOf(0 to 5L))).isNull()

		app = onAppThread { hook.run(sql, 1L, "b", null, 4L) }
		assertThat(awaitPaused().single().editedArgs).isEmpty()
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()
		assertThat(hook.ranWith!!.toList()).containsExactly(1L, "b", null, 4L).inOrder()
	}

	@Test
	fun editsCanBeTakenBackAndABadOneChangesNothing() {
		breakpoints.add(regex("update"))
		val app = onAppThread { hook.run("UPDATE foo SET a = ?, b = ?", 1L, 2L) }
		val id = awaitPaused().single().id
		breakpoints.edit(id, mapOf(0 to 8L, 1 to 9L))
		for (bad in listOf(-1, 2)) {
			val edits = mapOf(0 to 7L, bad to 7L)
			assertThrows(IndexOutOfBoundsException::class.java) { breakpoints.edit(id, edits, reset = true) }
		}
		assertThat(breakpoints.paused().single().args).containsExactly(8L, 9L).inOrder()

		val left = breakpoints.edit(id, mapOf(1 to 3L), reset = true)!!
		assertThat(left.args).containsExactly(1L, 3L).inOrder()
		assertThat(left.editedArgs).containsExactly(1)
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()
		assertThat(hook.ranWith!!.toList()).containsExactly(1L, 3L).inOrder()
	}

	@Test
	fun theColumnsOfTheValuesAreAskedOnlyForAStatementThatPauses() {
		val columns = listOf(ParameterColumn("foo", "id"), null)
		parameterColumns = { columns }
		breakpoints.add(regex("limit"))
		hook.run("SELECT * FROM foo WHERE id = ?", 1L)
		assertThat(columnsAsked).isEmpty()

		onAppThread { hook.run("SELECT * FROM foo WHERE id = ? LIMIT ?", 1L, 2L) }
		assertThat(awaitPaused().single().argColumns).isEqualTo(columns)
		assertThat(columnsAsked).containsExactly("SELECT * FROM foo WHERE id = ? LIMIT ?" to 2)
		breakpoints.resumeAll(record = true)
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.argColumns,
		).isEqualTo(columns)

		onAppThread { hook.run("SELECT * FROM foo LIMIT 1") }
		awaitPaused()
		breakpoints.resumeAll()
		assertThat(columnsAsked).hasSize(1)
	}

	@Test
	fun aFailureToTellTheColumnsIsLoggedOnceAndTheStatementStillPauses() {
		parameterColumns = { throw DebugEngineException(7, "out of memory") }
		breakpoints.add(regex("limit"))
		repeat(2) {
			onAppThread { hook.run("SELECT * FROM foo LIMIT ?", 1L) }
			assertThat(awaitPaused().single().argColumns).isEmpty()
			breakpoints.resumeAll()
		}
		assertThat(logged).hasSize(1)
	}

	@Test
	fun onlyAStatementThatPausesIsExplainedOnTheAppsThread() {
		breakpoints.add(regex("limit"), recordIfWriteLocked = true)
		hook.run("SELECT * FROM foo")
		locks.state = WRITING
		hook.run("SELECT 1 LIMIT 1")
		assertThat(explained).isEmpty()
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.explanation,
		).isNull()

		locks.state = TransactionState()
		onAppThread { hook.run("SELECT 2 LIMIT ?", 1L) }
		val statement = awaitPaused().single()
		assertThat(statement.explanation).isEqualTo(StatementExplanation("tree", PLAN, null))
		assertThat(explained).containsExactly("SELECT 2 LIMIT ?" to "app")
		assertThat(breakpoints.edit(statement.id, mapOf(0 to 2L))!!.explanation).isEqualTo(statement.explanation)
	}

	@Test
	fun aStatementThatCannotBeExplainedStillPausesAndSaysWhy() {
		breakpoints.add(regex("select"))
		for (failure in listOf(DebugEngineException(1, "no printer"), UnsatisfiedLinkError("no printer"))) {
			explainStatement = { throw failure }
			onAppThread { hook.run("SELECT 1") }
			assertThat(awaitPaused().single().explanation).isEqualTo(StatementExplanation(null, emptyList(), "no printer"))
			breakpoints.resumeAll()
		}
	}

	/** Runs [sql] as the app does, and returns what the hook threw. */
	private fun thrownBy(sql: String): Throwable? =
		try {
			hook.run(sql)
			null
		} catch (t: Throwable) {
			t
		}

	@Test
	fun otherConnectionsAreMadeToWaitOnlyForAPauseThatHoldsALock() {
		breakpoints.add(regex("insert"))
		hook.run("SELECT 1")
		hook.run("PRAGMA Busy_Timeout = 9000")
		assertThat(locks.calls).containsExactly("wait true", "wait false").inOrder()

		for (state in listOf(TransactionState(), TransactionState(open = true), TransactionState(open = true, locks = true))) {
			locks.calls.clear()
			locks.state = state
			val app = onAppThread { hook.run("INSERT INTO t VALUES (1)") }
			val paused = awaitPaused().single()
			assertThat(paused.transaction).isEqualTo(state)
			app.join(50)
			val begins = if (state.locks) listOf("pause true") else emptyList()
			assertThat(locks.calls).containsExactlyElementsIn(listOf("wait true") + begins).inOrder()
			breakpoints.resume(paused.id)
			assertThat(app.finishes()).isTrue()
			assertThat(locks.calls.drop(1)).isEqualTo(if (state.locks) listOf("pause true", "pause false") else emptyList<String>())
		}
	}

	@Test
	fun anAbortedTransactionFailsEveryStatementUntilTheAppEndsIt() {
		val breakpoint = breakpoints.add(regex("values \\(1\\)"))
		locks.state = WRITING
		val thrown = CopyOnWriteArrayList<Throwable?>()
		var hookedUntilTheEnd = false
		val app =
			onAppThread {
				thrown += thrownBy("INSERT INTO t VALUES (1)")
				// Not what the hook is still there for
				breakpoints.remove(breakpoints.add(regex("other")).id)
				for (sql in listOf("INSERT INTO t VALUES (2)", "SELECT 1", "SAVEPOINT a", "RELEASE a")) thrown += thrownBy(sql)
				hookedUntilTheEnd = hook.callback != null
				thrownBy("ROLLBACK;")?.let { throw it }
			}
		val paused = awaitPaused().single()
		breakpoints.remove(breakpoint.id)
		assertThat(hook.callback).isNull()

		assertThat(breakpoints.abortTransaction(paused.id)).isTrue()

		assertThat(app.finishes()).isTrue()
		assertThat(thrown).hasSize(5)
		for (t in thrown) assertThat(t).isInstanceOf(SQLiteAbortException::class.java)
		assertThat(locks.calls).containsExactly("wait true", "pause true", "abort", "pause false").inOrder()
		assertThat(hookedUntilTheEnd).isTrue()
		assertThat(hook.callback).isNull()
		assertThat(breakpoints.abortTransaction(paused.id)).isFalse()
	}

	/** [then] runs next on the same thread. Returns what that threw. */
	private fun abortAtInsertThen(then: () -> Throwable?): Throwable? {
		val breakpoint = breakpoints.add(regex("insert"))
		locks.state = WRITING
		var thrown: Throwable? = null
		val app =
			onAppThread {
				thrownBy("INSERT INTO t VALUES (1)")
				thrown = then()
			}
		breakpoints.abortTransaction(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
		breakpoints.remove(breakpoint.id)
		return thrown
	}

	@Test
	fun aCommitOfAnAbortedTransactionFailsAndEndsIt() {
		assertThat(abortAtInsertThen { thrownBy("COMMIT;") }).isInstanceOf(SQLiteAbortException::class.java)
		assertThat(hook.callback).isNull()
	}

	@Test
	fun anAbortedSavepointEndsWithTheAppsNextTransactionOrOnAnotherThread() {
		assertThat(abortAtInsertThen { thrownBy("BEGIN EXCLUSIVE;") }).isNull()
		assertThat(locks.calls).contains("end")
		assertThat(hook.callback).isNull()

		locks.calls.clear()
		abortAtInsertThen { null }
		assertThat(thrownBy("SELECT 1")).isNull()
		assertThat(locks.calls).contains("end")
		assertThat(hook.callback).isNull()
	}

	@Test
	fun anAbortedTransactionThatTheAppEndedUnseenIsForgotten() {
		assertThat(
			abortAtInsertThen {
				locks.state = TransactionState()
				thrownBy("SELECT 1")
			},
		).isNull()
		assertThat(locks.calls).doesNotContain("end")
	}

	@Test
	fun abortingAtARollbackLetsItRun() {
		breakpoints.add(regex("rollback"))
		locks.state = WRITING
		var thrown: Throwable? = null
		val app = onAppThread { thrown = thrownBy("ROLLBACK;") }
		breakpoints.abortTransaction(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isNull()
		assertThat(locks.calls).contains("abort")
	}

	@Test
	fun aBreakpointThatRecordsPausesOnlyWithoutTheWriteLock() {
		breakpoints.add(regex("insert"), recordIfWriteLocked = true)
		locks.state = WRITING
		// On this thread, which a pause would hang
		repeat(StatementBreakpoints.MAX_RECORDED + 2) { hook.run("INSERT INTO t VALUES (?)", it) }
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(locks.calls).doesNotContain("pause true")
		val record = breakpoints.recorded(clear = true)
		assertThat(record.dropped).isEqualTo(2)
		assertThat(record.statements.map { it.args.single() }).isEqualTo((2..StatementBreakpoints.MAX_RECORDED + 1).toList())
		assertThat(breakpoints.recorded().statements).isEmpty()
		assertThat(breakpoints.recorded().dropped).isEqualTo(0)

		locks.state = TransactionState(open = true, locks = true)
		val app = onAppThread { hook.run("INSERT INTO t VALUES (1)") }
		val paused = awaitPaused().single()
		breakpoints.resume(paused.id, record = true)
		assertThat(app.finishes()).isTrue()
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.id,
		).isEqualTo(paused.id)
	}

	@Test
	fun aRecordedStatementIsACopyOfLimitedSize() {
		breakpoints.add(regex("insert"), recordIfWriteLocked = true)
		locks.state = WRITING
		val blob = byteArrayOf(1, 2)
		val changing = StringBuilder("abc")
		val long = "x".repeat(PausedStatement.MAX_RECORDED_CHARS)
		hook.run("INSERT INTO t VALUES (?)" + " ".repeat(20_000), blob, changing, 5, null, long, "y")
		blob[0] = 9
		changing.append("d")

		val recorded = breakpoints.recorded().statements.single()
		assertThat(recorded.args[0] as ByteArray).isEqualTo(byteArrayOf(1, 2))
		assertThat(recorded.args.subList(1, 4)).containsExactly("abc", 5, null).inOrder()
		assertThat(recorded.args[4]).isEqualTo(long.drop(5))
		assertThat(recorded.args[5]).isEqualTo("")
		assertThat(recorded.cutArgs).containsExactly(4, 5)
		assertThat(recorded.argCount).isEqualTo(6)
		assertThat(recorded.sql).hasLength(PausedStatement.MAX_RECORDED_CHARS)
	}

	@Test
	fun aStatementStillPausesWhenItsLocksAreNotKnown() {
		breakpoints.add(regex("insert"))
		locks.broken = true
		val app = onAppThread { hook.run("INSERT INTO t VALUES (1)") }
		val paused = awaitPaused().single()
		assertThat(paused.transaction).isEqualTo(TransactionState())
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()
		assertThat(logged).hasSize(1)
	}

	@Test
	fun aFailedStatementThrowsOnTheAppsThreadInsteadOfRunning() {
		breakpoints.add(regex("select"))
		var ran = false
		var thrown: Throwable? = null
		val app =
			onAppThread {
				thrown =
					runCatching {
						hook.run("SELECT 1")
						ran = true
					}.exceptionOrNull()
			}
		val id = awaitPaused().single().id

		assertThat(breakpoints.fail(id) { IllegalStateException(Thread.currentThread().name) }).isTrue()

		assertThat(app.finishes()).isTrue()
		assertThat(ran).isFalse()
		assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
		assertThat(thrown).hasMessageThat().isEqualTo("app")
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(breakpoints.fail(id) { IllegalStateException() }).isFalse()
		assertThat(breakpoints.list()).hasSize(1)
	}

	@Test
	fun onlyTheChosenStatementFails() {
		breakpoints.add(regex("select"))
		val thrown = CopyOnWriteArrayList<String>()
		val apps =
			listOf("SELECT 1", "SELECT 2").map { sql ->
				onAppThread { runCatching { hook.run(sql) }.onFailure { thrown += sql } }
			}
		val second = awaitPaused(2).single { it.sql == "SELECT 2" }

		breakpoints.fail(second.id) { IllegalStateException() }
		breakpoints.resumeAll()

		assertThat(apps.all { it.finishes() }).isTrue()
		assertThat(thrown).containsExactly("SELECT 2")
	}

	@Test
	fun aStatementCanStopOnceMoreWithItsOutcomeAfterItRan() {
		breakpoints.add(regex("update"))
		hook.outcome = StatementOutcome(ResultKind.CHANGED_ROWS, 3, null)
		val app = onAppThread { hook.run("UPDATE foo SET a = ?", 1L) }
		val before = awaitPaused().single()
		assertThat(before.outcome).isNull()
		breakpoints.edit(before.id, mapOf(0 to 2L))
		// Its breakpoint going, and the hook with it, does not lose the stop.
		breakpoints.remove(before.breakpointId)
		hook.ranWith = null
		locks.state = WRITING

		breakpoints.resume(before.id, stopAfter = true)

		val after = awaitOutcome()
		assertThat(after.id).isEqualTo(before.id)
		assertThat(after.outcome).isEqualTo(hook.outcome)
		assertThat(after.args).containsExactly(2L)
		assertThat(after.transaction).isEqualTo(WRITING)
		assertThat(hook.ranWith).asList().containsExactly(2L)
		app.join(50)
		assertThat(app.isAlive).isTrue()
		assertThrows(IllegalStateException::class.java) { breakpoints.edit(after.id, mapOf(0 to 4L)) }

		// There is no third stop.
		breakpoints.resume(after.id, stopAfter = true)
		assertThat(app.finishes()).isTrue()
		assertThat(hook.callback).isNull()
	}

	@Test
	fun aStatementHasWhatSqliteLoggedForIt() {
		val breakpoint = breakpoints.add(regex("update"))
		assertThat(messages.keeps).containsExactly(true)
		messages.kept += "of a statement before"
		hook.run("SELECT 1")
		messages.kept += "compiled"
		hook.running = { messages.kept += listOf("compiled", "ran") }
		val app = onAppThread { hook.run(update) }
		val before = awaitPaused().single()
		assertThat(before.messages).containsExactly("compiled")
		breakpoints.resume(before.id, stopAfter = true)
		val after = awaitOutcome()
		assertThat(after.messages).containsExactly("compiled", "ran").inOrder()
		breakpoints.resume(after.id)
		assertThat(app.finishes()).isTrue()

		// One that stops only after it ran, and then one that cannot be compiled
		breakpoints.remove(breakpoint.id)
		breakpoints.add(regex("update|foo"), onlyIfFailed = true)
		hook.outcome = StatementOutcome(null, 0, "disk I/O error")
		messages.kept += "compiled"
		val failing = onAppThread { hook.run(update) }
		assertThat(awaitPaused().single().messages).containsExactly("compiled", "ran").inOrder()
		breakpoints.resumeAll()
		assertThat(failing.finishes()).isTrue()

		// SQLite can say the same again, and much.
		messages.kept += "compiled"
		hook.running = { messages.kept += listOf("compiled") + (1..8).map { "line $it" } }
		val much = onAppThread { hook.run(update) }
		assertThat(awaitPaused().single().messages).isEqualTo((1..8).map { "line $it" })
		breakpoints.resumeAll()
		assertThat(much.finishes()).isTrue()
		messages.kept += "syntax error"
		val wrong = onAppThread { notCompiled("SELECT * FROM foo") }
		assertThat(awaitPaused().single().messages).containsExactly("syntax error")
		breakpoints.list().forEach { breakpoints.remove(it.id) }
		breakpoints.resumeAll()
		assertThat(wrong.finishes()).isTrue()
		assertThat(messages.keeps.last()).isFalse()
	}

	private fun awaitOutcome(): PausedStatement {
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (true) {
			breakpoints.paused().find { it.outcome != null }?.let { return it }
			check(System.nanoTime() < end) { "no statement stopped after it ran" }
			Thread.sleep(2)
		}
	}

	@Test
	fun aStatementStopsAfterOnlyIfAsked() {
		breakpoints.add(regex("select"))
		val app = onAppThread { hook.run("SELECT 1") }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aStatementThatRanCanStillFailOrHaveItsTransactionAborted() {
		breakpoints.add(regex("insert"))
		var thrown: Throwable? = null
		val sql = "INSERT INTO foo VALUES (1)"
		var app = onAppThread { thrown = thrownBy(sql) }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		breakpoints.fail(awaitOutcome().id) { IllegalArgumentException("chosen") }
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java)

		locks.state = WRITING
		app = onAppThread { thrown = thrownBy(sql) ?: return@onAppThread }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		breakpoints.abortTransaction(awaitOutcome().id)
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isInstanceOf(SQLiteAbortException::class.java)
		assertThat(locks.calls).contains("abort")
	}

	@Test
	fun aBeginThatIsAbortedAfterItRanLeavesNothingToFail() {
		breakpoints.add(regex("begin"))
		var thrown: Throwable? = null
		var next: Throwable? = null
		val app =
			onAppThread {
				thrown = thrownBy("BEGIN EXCLUSIVE;")
				next = thrownBy("SELECT 1")
			}
		val id = awaitPaused().single().id
		locks.state = WRITING
		breakpoints.resume(id, stopAfter = true)
		breakpoints.abortTransaction(awaitOutcome().id)
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).isInstanceOf(SQLiteAbortException::class.java)
		// The session rolls back what is left, so the app's next statement is its own again.
		assertThat(next).isNull()
	}

	@Test
	fun aBeginAbortedBeforeItRanLeavesASavepointsTransactionToFail() {
		breakpoints.add(regex("begin"))
		var next: Throwable? = null
		val app =
			onAppThread {
				thrownBy("BEGIN EXCLUSIVE;")
				next = thrownBy("SELECT 1")
			}
		val id = awaitPaused().single().id
		locks.state = WRITING
		breakpoints.abortTransaction(id)
		assertThat(app.finishes()).isTrue()
		assertThat(next).isInstanceOf(SQLiteAbortException::class.java)
	}

	@Test
	fun resumingAllEndsTheStopsToComeAndTheirHook() {
		locks.undoable = false
		val breakpoint = breakpoints.add(regex("select"))
		var ends: (() -> Unit)? = null
		val app =
			onAppThread {
				val callback = hook.callback!!
				callback.before("/data/a.db", "SELECT 1", null, SQLITE3)
				ends = { callback.after(SQLITE3, hook.outcome) }
			}
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		assertThat(app.finishes()).isTrue()
		breakpoints.remove(breakpoint.id)
		assertThat(hook.callback).isNotNull()

		breakpoints.resumeAll()

		assertThat(hook.callback).isNull()
		assertThat(onAppThread { ends!!() }.finishes()).isTrue()
	}

	@Test
	fun resumingAllAtOnceAlsoEndsAStopJustAskedFor() {
		breakpoints.add(regex("select"))
		// The gap is short, so more than once
		repeat(200) {
			val app = onAppThread { hook.run("SELECT 1") }
			breakpoints.resume(awaitPaused().single().id, stopAfter = true)
			breakpoints.resumeAll()
			// It can have stopped before resumeAll, which then ended the pause itself.
			assertThat(app.finishes()).isTrue()
		}
	}

	@Test
	fun theStopAfterItRanEndsByItselfToo() {
		breakpoints.add(regex("select"), autoResumeMs = 500)
		val app = onAppThread { hook.run("SELECT 1") }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		awaitOutcome()
		assertThat(app.finishes()).isTrue()
		assertThat(breakpoints.paused()).isEmpty()
	}

	@Test
	fun aStatementThatEndedUnseenIsForgottenAtTheConnectionsNextOne() {
		breakpoints.add(regex("select"))
		val app = onAppThread { hook.callback!!.before("/data/a.db", "SELECT 1", null, SQLITE3) }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		assertThat(app.finishes()).isTrue()

		val next = onAppThread { hook.run("DELETE FROM foo") }
		assertThat(next.finishes()).isTrue()
	}

	@Test
	fun withoutCodeOnTheGoNothingStopsAfterItRan() {
		breakpoints.add(regex("select"))
		val app =
			onAppThread {
				val callback = hook.callback!!
				callback.before("/data/a.db", "SELECT 1", null, SQLITE3)
				breakpoints.setClientLost(true)
				callback.after(SQLITE3, hook.outcome)
			}
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		assertThat(app.finishes()).isTrue()
		assertThat(stranded).isEmpty()
	}

	private val slow = { Thread.sleep(80) }

	@Test
	fun aSlowStatementStopsOnlyAfterItRan() {
		val breakpoint = breakpoints.add(regex("update"), slowerThanMs = 50)
		hook.outcome = StatementOutcome(ResultKind.CHANGED_ROWS, 3, null)
		var pausedBefore: Int? = null
		hook.running = {
			pausedBefore = breakpoints.paused().size
			// Nothing is compiled for a statement that may turn out to be fast.
			assertThat(explained).isEmpty()
			locks.state = WRITING
			slow()
		}
		parameterColumns = { listOf(ParameterColumn("bar", "name")) }
		val app = onAppThread { hook.run(update, 1L) }

		val statement = awaitPaused().single()
		assertThat(pausedBefore).isEqualTo(0)
		assertThat(statement.id).isEqualTo(1)
		assertThat(statement.breakpointId).isEqualTo(breakpoint.id)
		assertThat(statement.sql).isEqualTo(update)
		assertThat(statement.database).isEqualTo("/data/a.db")
		assertThat(statement.args).containsExactly(1L)
		assertThat(statement.argColumns).containsExactly(ParameterColumn("bar", "name"))
		assertThat(statement.explanation?.plan).isEqualTo(PLAN)
		assertThat(statement.outcome).isEqualTo(hook.outcome)
		assertThat(statement.ranMs).isAtLeast(80)
		assertThat(statement.transaction).isEqualTo(WRITING)
		assertThat(statement.pausedAtMs).isEqualTo(7)
		breakpoints.resume(statement.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aFastStatementOrAnotherOneDoesNotStop() {
		breakpoints.add(regex("update"), slowerThanMs = 5_000)
		breakpoints.add(regex("delete"), slowerThanMs = 1)
		hook.running = slow
		assertThat(onAppThread { hook.run(update) }.finishes()).isTrue()
		assertThat(explained).isEmpty()
	}

	@Test
	fun aWaitForThePauseOfAnotherStatementDoesNotCount() {
		breakpoints.add(slowerThanMs = 50)
		locks.waitedOut = 1_000
		hook.running = {
			slow()
			locks.waitedOut += 10_000
		}
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
	}

	@Test
	fun theTimeAStatementPausedBeforeDoesNotCountAndItsSlowRunStopsItAgain() {
		breakpoints.add(regex("select"))
		val timed = breakpoints.add(slowerThanMs = 50)
		var app = onAppThread { hook.run("SELECT 1", 1L) }
		awaitPaused()
		Thread.sleep(80)
		breakpoints.resume(breakpoints.paused().single().id)
		assertThat(app.finishes()).isTrue()

		hook.running = slow
		app = onAppThread { hook.run("SELECT 1", 1L) }
		val before = awaitPaused().single()
		breakpoints.edit(before.id, mapOf(0 to 2L))
		breakpoints.resume(before.id)
		val after = awaitOutcome()
		assertThat(after.id).isEqualTo(before.id)
		assertThat(after.breakpointId).isEqualTo(timed.id)
		assertThat(after.args).containsExactly(2L)
		assertThat(after.editedArgs).containsExactly(0)
		assertThat(explained).hasSize(2)
		breakpoints.resume(after.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun theTablesOfASlowStatementAreAskedBeforeItRunsAsItCanDropThem() {
		breakpoints.add(table = TableCondition(regex("bar"), setOf(TableVerb.INSERT)), slowerThanMs = 50)
		hook.running = {
			check(asked.size == 1)
			slow()
		}
		val app = onAppThread { hook.run(copy) }
		assertThat(awaitPaused().single().access).isEqualTo(TableAccess(TableVerb.INSERT, "bar", null, null))
		assertThat(asked).hasSize(1)
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aTimedBreakpointRemovedWhileItsStatementRunsDoesNotStopIt() {
		val breakpoint = breakpoints.add(slowerThanMs = 50)
		// Keeps the hook
		breakpoints.add(regex("delete"))
		hook.running = {
			breakpoints.remove(breakpoint.id)
			slow()
		}
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
	}

	@Test
	fun anotherTimeLimitStopsAStatementIfTheFirstWasRemovedWhileItRan() {
		val removed = breakpoints.add(slowerThanMs = 50)
		val left = breakpoints.add(slowerThanMs = 60)
		hook.running = {
			breakpoints.remove(removed.id)
			slow()
		}
		val app = onAppThread { hook.run("SELECT 1") }
		val paused = awaitPaused().single()
		assertThat(paused.breakpointId).isEqualTo(left.id)
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aRestoredTimeLimitTurnedOnWhileItsStatementRunsStillStopsIt() {
		val saved = breakpoints.add(slowerThanMs = 50)
		breakpoints.remove(saved.id)
		breakpoints.restore(listOf(saved))
		breakpoints.clientSeen()
		hook.running = {
			breakpoints.setEnabled(saved.id, true)
			slow()
		}
		val app = onAppThread { hook.run("SELECT 1") }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun resumingAllDoesNotTurnATimeLimitOff() {
		breakpoints.add(slowerThanMs = 50)
		hook.running = {
			breakpoints.resumeAll()
			slow()
		}
		val app = onAppThread { hook.run("SELECT 1") }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aSlowStatementIsRecordedInsteadIfItsTransactionStillHoldsTheWriteLock() {
		breakpoints.add(slowerThanMs = 50, recordIfWriteLocked = true)
		locks.state = WRITING
		hook.running = slow
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.outcome,
		).isEqualTo(hook.outcome)

		// A commit no longer holds it when it ends.
		hook.running = {
			slow()
			locks.state = TransactionState()
		}
		val app = onAppThread { hook.run("COMMIT;") }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
	}

	private val failed = StatementOutcome(ResultKind.CHANGED_ROWS, 0, "SQLiteConstraintException: no")

	@Test
	fun onlyAStatementThatFailedStopsAndOnlyAfterItRan() {
		val breakpoint = breakpoints.add(regex("update"), onlyIfFailed = true)
		assertThat(onAppThread { hook.run(update, 1L) }.finishes()).isTrue()
		assertThat(explained).isEmpty()

		hook.outcome = failed
		assertThat(onAppThread { hook.run("DELETE FROM foo") }.finishes()).isTrue()
		var pausedBefore: Int? = null
		hook.running = { pausedBefore = breakpoints.paused().size }
		val app = onAppThread { hook.run(update, 1L) }
		val statement = awaitPaused().single()
		assertThat(pausedBefore).isEqualTo(0)
		assertThat(statement.breakpointId).isEqualTo(breakpoint.id)
		assertThat(statement.args).containsExactly(1L)
		assertThat(statement.outcome).isEqualTo(failed)
		breakpoints.resume(statement.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aFailureStopsAStatementWithATimeLimitOnlyIfItWasSlowToo() {
		breakpoints.add(slowerThanMs = 50, onlyIfFailed = true)
		hook.running = slow
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
		hook.outcome = failed
		val app = onAppThread { hook.run("SELECT 1") }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
		hook.running = {}
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
	}

	@Test
	fun aStatementThatPausedBeforeItRanStopsAgainWithTheSameIdIfItFailed() {
		breakpoints.add(regex("select"))
		val later = breakpoints.add(onlyIfFailed = true)
		hook.outcome = failed
		val app = onAppThread { hook.run("SELECT 1") }
		val before = awaitPaused().single()
		breakpoints.resume(before.id)
		val after = awaitOutcome()
		assertThat(after.id).isEqualTo(before.id)
		assertThat(after.breakpointId).isEqualTo(later.id)
		breakpoints.resume(after.id)
		assertThat(app.finishes()).isTrue()
	}

	private fun undoCalls() = locks.calls.filter { it == "undo begins" || it == "undone" || it == "kept" }

	/** Stops [update] after it ran, has [end] end that, and returns what the app gets. */
	private fun stopAfterRunning(end: (PausedStatement) -> Any): Throwable? {
		var thrown: Throwable? = null
		val app = onAppThread { thrown = runCatching { hook.run(update) }.exceptionOrNull() }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		val statement = awaitOutcome()
		assertThat(undoCalls()).containsExactly("undo begins")
		end(statement)
		assertThat(app.finishes()).isTrue()
		return thrown
	}

	@Test
	fun whatAStatementChangedIsKeptOrUndoneAsAsked() {
		breakpoints.add(regex("update"))
		val ends =
			listOf<Pair<(PausedStatement) -> Any, String>>(
				{ s: PausedStatement -> breakpoints.resume(s.id) } to "kept",
				{ s: PausedStatement -> breakpoints.resume(s.id, record = true, undo = true) } to "undone",
				{ s: PausedStatement -> breakpoints.fail(s.id) { IllegalStateException() } } to "undone",
				{ s: PausedStatement -> breakpoints.fail(s.id, undo = false) { IllegalStateException() } } to "kept",
				{ _: PausedStatement -> breakpoints.resumeAll() } to "kept",
			)
		for ((end, expected) in ends) {
			locks.calls.clear()
			stopAfterRunning {
				assertThat(it.canUndo).isTrue()
				end(it)
			}
			assertThat(undoCalls()).containsExactly("undo begins", expected).inOrder()
		}
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.undone,
		).isTrue()
	}

	@Test
	fun abortingTheTransactionLeavesNothingToKeep() {
		breakpoints.add(regex("update"))
		locks.state = WRITING
		stopAfterRunning { breakpoints.abortTransaction(it.id) }
		assertThat(undoCalls()).containsExactly("undo begins")
	}

	@Test
	fun theAppGetsTheErrorOfAChangeThatCannotBeSaved() {
		breakpoints.add(regex("update"))
		locks.saveError = DebugEngineException(787, "FOREIGN KEY constraint failed")
		val thrown = stopAfterRunning { breakpoints.resume(it.id) }
		assertThat(thrown).isInstanceOf(SQLiteConstraintException::class.java)
	}

	@Test
	fun aStatementThatFailedOrIsNoWriteCannotBeUndone() {
		breakpoints.add(regex("update"))
		hook.outcome = failed
		var app = onAppThread { hook.run(update) }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		assertThat(awaitOutcome().canUndo).isFalse()
		// Before the pause, which would else keep the lock.
		assertThat(undoCalls()).containsExactly("undo begins", "kept").inOrder()
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()

		locks.undoable = false
		locks.calls.clear()
		hook.outcome = StatementOutcome(null, 0, null)
		app = onAppThread { hook.run(update) }
		breakpoints.resume(awaitPaused().single().id, stopAfter = true)
		val statement = awaitOutcome()
		assertThat(statement.canUndo).isFalse()
		breakpoints.resume(statement.id, undo = true)
		assertThat(app.finishes()).isTrue()
		assertThat(undoCalls()).containsExactly("undo begins")
	}

	/** What a statement that does not stop calls. */
	private fun undoCallsOf(
		open: Boolean,
		set: () -> Breakpoint,
	): List<String> {
		locks.calls.clear()
		locks.state = TransactionState(open = open)
		val breakpoint = set()
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
		breakpoints.remove(breakpoint.id)
		return undoCalls()
	}

	@Test
	fun onlyAStatementThatTheUserMayWantToUndoCanBe() {
		val both = listOf("undo begins", "kept")
		for (open in listOf(true, false)) {
			assertThat(undoCallsOf(open) { breakpoints.add(rows = 5L..5L) }).isEqualTo(both)
			assertThat(undoCallsOf(open) { breakpoints.add(onlyIfFailed = true) }).isEmpty()
			assertThat(undoCallsOf(open) { breakpoints.add(slowerThanMs = 5000) }).isEqualTo(if (open) both else emptyList<String>())
			assertThat(undoCallsOf(open) { breakpoints.add(rows = 5L..5L, recordIfWriteLocked = true) })
				.isEqualTo(if (open) both else emptyList<String>())
			assertThat(undoCallsOf(open) { breakpoints.add(rows = 5L..5L, slowerThanMs = 5000) })
				.isEqualTo(if (open) both else emptyList<String>())
		}
	}

	@Test
	fun aBreakpointRemovedWhileItsStatementRunsStillEndsTheUndo() {
		val breakpoint = breakpoints.add(rows = 5L..5L)
		hook.running = {
			breakpoints.remove(breakpoint.id)
			breakpoints.resumeAll()
		}
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()
		assertThat(undoCalls()).containsExactly("undo begins", "kept").inOrder()
		assertThat(hook.callback).isNull()
	}

	@Test
	fun aStatementThatRunsInsideAnotherLeavesItsUndoAlone() {
		breakpoints.add(rows = 5L..5L)
		hook.outcome = query(5)
		var ran: List<String>? = null
		hook.running = {
			hook.running = {}
			locks.running = true
			hook.run("SELECT 2")
			hook.run("SELECT 3")
			locks.running = false
			ran = undoCalls()
		}
		val app = onAppThread { hook.run("SELECT 1") }
		val statement = awaitPaused().single()
		assertThat(ran).containsExactly("undo begins")
		assertThat(statement.sql).isEqualTo("SELECT 1")
		assertThat(statement.canUndo).isTrue()
		breakpoints.resume(statement.id)
		assertThat(app.finishes()).isTrue()
		assertThat(undoCalls()).containsExactly("undo begins", "kept").inOrder()
	}

	@Test
	fun aSavedBreakpointTakesNoLockWhileItWaitsForAClient() {
		breakpoints.restore(listOf(Breakpoint(1, null, null, null, false, rows = 5L..5L)))
		hook.outcome = query(5)
		val app = onAppThread { hook.run("SELECT 1") }
		Thread.sleep(20)
		breakpoints.clientSeen()
		assertThat(awaitPaused().single().canUndo).isFalse()
		assertThat(undoCalls()).isEmpty()
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aStatementWhoseEndWasNotReportedIsKeptBeforeTheNextOne() {
		breakpoints.add(rows = 5L..5L)
		hook.callback!!.before("/data/a.db", "SELECT 1", null, SQLITE3)
		assertThat(undoCalls()).containsExactly("undo begins")
		hook.run("SELECT 1")
		assertThat(undoCalls()).containsExactly("undo begins", "kept", "undo begins", "kept").inOrder()
	}

	/** Whether a statement that ends with [outcome] stops after it ran. */
	private fun stops(
		outcome: StatementOutcome,
		changedRows: Long? = null,
		sql: String = "SELECT 1",
	): Boolean {
		hook.outcome = outcome
		changed = { asked -> changedRows.also { check(asked == sql) } }
		val app = onAppThread { hook.run(sql) }
		while (app.isAlive && breakpoints.paused().isEmpty()) Thread.sleep(2)
		val statement = breakpoints.paused().singleOrNull()
		breakpoints.resumeAll()
		assertThat(app.finishes()).isTrue()
		if (statement != null) assertThat(statement.outcome).isEqualTo(outcome.copy(changedRows = changedRows))
		return statement != null
	}

	private fun query(rows: Long) = StatementOutcome(ResultKind.ROWS, rows, null)

	@Test
	fun aStatementStopsIfItsNumberOfRowsIsInTheRange() {
		val breakpoint = breakpoints.add(rows = 2L..4L)
		assertThat((1L..5L).filter { stops(query(it)) }).containsExactly(2L, 3L, 4L)
		breakpoints.remove(breakpoint.id)

		breakpoints.add(rows = 0L..0L)
		assertThat((0L..1L).filter { stops(query(it)) }).containsExactly(0L)
		assertThat(logged).isEmpty()
	}

	@Test
	fun theRowsAStatementChangedCountWhateverTheAppAskedFor() {
		breakpoints.add(rows = 3L..3L)
		for (kind in listOf(null) + ResultKind.entries) {
			assertThat(stops(StatementOutcome(kind, 9, null), changedRows = 3)).isTrue()
			assertThat(stops(StatementOutcome(kind, 3, null), changedRows = 9)).isFalse()
		}
	}

	@Test
	fun aStatementWithoutANumberOfRowsNeverStopsAtOne() {
		breakpoints.add(rows = 0..Long.MAX_VALUE)
		// The kind CHANGED_ROWS then has an earlier statement's.
		for (kind in listOf(null) + ResultKind.entries - ResultKind.ROWS) {
			assertThat(stops(StatementOutcome(kind, 3, null))).isFalse()
		}
		assertThat(stops(query(3).copy(error = "SQLiteException: no"))).isFalse()
		assertThat(onAppThread { notCompiled("SELECT * FROM foo") }.finishes()).isTrue()
	}

	@Test
	fun aRowCountAndATimeLimitMustBothBeMet() {
		breakpoints.add(slowerThanMs = 50, rows = 3L..3L)
		assertThat(stops(query(3))).isFalse()
		hook.running = slow
		assertThat(stops(query(2))).isFalse()
		assertThat(stops(query(3))).isTrue()
	}

	@Test
	fun rowsThatCannotBeCountedAreLoggedOnceAndTheStatementGoesOn() {
		breakpoints.add(rows = 0..Long.MAX_VALUE)
		changed = { throw UnsatisfiedLinkError() }
		hook.outcome = StatementOutcome(ResultKind.CHANGED_ROWS, 3, null)
		repeat(2) { assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue() }
		assertThat(logged).hasSize(1)
	}

	private fun notCompiled(sql: String) = hook.callback!!.notCompiled("/data/a.db", sql, SQLITE3, "no such table: foo")

	@Test
	fun aStatementThatCannotBeCompiledStopsAsFailed() {
		val breakpoint = breakpoints.add(regex("foo"), onlyIfFailed = true)
		assertThat(onAppThread { notCompiled("SELECT 1") }.finishes()).isTrue()

		locks.state = WRITING
		var thrown: Throwable? = null
		val app =
			onAppThread {
				thrown =
					try {
						notCompiled("SELECT * FROM foo")
						null
					} catch (t: Throwable) {
						t
					}
			}
		val statement = awaitPaused().single()
		assertThat(statement.breakpointId).isEqualTo(breakpoint.id)
		assertThat(statement.sql).isEqualTo("SELECT * FROM foo")
		assertThat(statement.outcome).isEqualTo(StatementOutcome(null, 0, "no such table: foo"))
		assertThat(statement.transaction).isEqualTo(WRITING)
		assertThat(statement.explanation?.tree).isEqualTo("tree")
		breakpoints.fail(statement.id) { IllegalStateException("mine") }
		assertThat(app.finishes()).isTrue()
		assertThat(thrown).hasMessageThat().isEqualTo("mine")
	}

	@Test
	fun aStatementThatCannotBeCompiledStopsAtNoOtherBreakpoint() {
		breakpoints.add(regex("foo"))
		breakpoints.add(regex("foo"), slowerThanMs = 1)
		breakpoints.add(regex("foo"), slowerThanMs = 1, onlyIfFailed = true)
		// SQLite is not asked for its tables, which would fail and be logged as a fault.
		breakpoints.add(table = TableCondition(regex("foo"), setOf(TableVerb.READ)), onlyIfFailed = true)
		assertThat(onAppThread { notCompiled("SELECT * FROM foo") }.finishes()).isTrue()
		assertThat(asked).isEmpty()
		assertThat(logged).isEmpty()
	}

	@Test
	fun aStatementThatDoesNotMatchRunsAtOnce() {
		breakpoints.add(regex("limit [12][0-9];"))

		// Too few digits, and no semicolon.
		assertThat(onAppThread { hook.run("SELECT * FROM foo LIMIT 1;") }.finishes()).isTrue()
		assertThat(onAppThread { hook.run("SELECT * FROM foo LIMIT 18") }.finishes()).isTrue()
	}

	/** What met the condition, or null if the statement ran without a pause. */
	private fun pausesAt(
		sql: String,
		table: TableCondition,
		sqlPattern: Regex? = null,
	): TableAccess? {
		val breakpoint = breakpoints.add(sqlPattern, table)
		val app = onAppThread { hook.run(sql) }
		while (app.isAlive && breakpoints.paused().isEmpty()) Thread.sleep(2)
		val access = breakpoints.paused().singleOrNull()?.access
		breakpoints.resumeAll()
		breakpoints.remove(breakpoint.id)
		assertThat(app.finishes()).isTrue()
		return access
	}

	@Test
	fun aTableConditionIsMetByOneAccessThatMeetsBothParts() {
		val all = TableVerb.entries.toSet()
		val read = accesses.getValue(copy)[1]

		assertThat(pausesAt(copy, TableCondition(regex("FOO_1"), all))).isEqualTo(read)
		assertThat(pausesAt(copy, TableCondition(regex("foo.*"), setOf(TableVerb.READ)))).isEqualTo(read)
		assertThat(pausesAt(copy, TableCondition(null, setOf(TableVerb.READ)))).isEqualTo(read)
		// Part of a name, a verb done to another table, and a verb done to none.
		assertThat(pausesAt(copy, TableCondition(regex("foo"), all))).isNull()
		assertThat(pausesAt(copy, TableCondition(regex("bar"), setOf(TableVerb.READ)))).isNull()
		assertThat(pausesAt(copy, TableCondition(null, setOf(TableVerb.DELETE)))).isNull()
		assertThat(pausesAt("SELECT 1", TableCondition(null, all))).isNull()
		assertThat(logged).isEmpty()
	}

	@Test
	fun aColumnConditionIsMetByTheSameAccessAsTheTableAndTheVerb() {
		val (_, id, name) = accesses.getValue(update)
		val both = TableCondition.COLUMN_VERBS

		assertThat(pausesAt(update, TableCondition(regex("bar"), both, regex("name")))).isEqualTo(name)
		assertThat(pausesAt(update, TableCondition(null, both, regex("i.")))).isEqualTo(id)
		// Even .* does not match a read of no column.
		assertThat(pausesAt(update, TableCondition(null, setOf(TableVerb.READ), regex(".*")))).isEqualTo(id)
		// A statement that reads and changes what matches is shown as the change.
		assertThat(pausesAt(update, TableCondition(null, both, regex(".*")))).isEqualTo(name)
		assertThat(pausesAt(update, TableCondition(regex("bar"), TableVerb.entries.toSet()))).isEqualTo(name.copy(column = null))
		// The column is only updated, part of its name, a column of no table, and an insert, which has none.
		assertThat(pausesAt(update, TableCondition(regex("bar"), setOf(TableVerb.READ), regex("name")))).isNull()
		assertThat(pausesAt(update, TableCondition(regex("bar"), both, regex("nam")))).isNull()
		assertThat(pausesAt(copy, TableCondition(regex("bar"), TableVerb.entries.toSet(), regex(".*")))).isNull()
		// Without a column condition no column is named: it would be the first of several.
		assertThat(pausesAt(update, TableCondition(null, setOf(TableVerb.UPDATE)))).isEqualTo(name.copy(column = null))
	}

	@Test
	fun theTextAndTheTableMustBothMatch() {
		val table = TableCondition(regex("bar"), setOf(TableVerb.INSERT))

		assertThat(pausesAt(copy, table, regex("^insert"))).isNotNull()
		assertThat(pausesAt(copy, table, regex("^select"))).isNull()
		assertThat(asked).hasSize(1)
	}

	@Test
	fun aStatementIsAskedForItsTablesOnceForAllBreakpoints() {
		breakpoints.add(table = TableCondition(regex("a"), TableVerb.entries.toSet()))
		breakpoints.add(table = TableCondition(regex("b"), TableVerb.entries.toSet()))

		assertThat(onAppThread { hook.run(copy) }.finishes()).isTrue()

		assertThat(asked).containsExactly(copy)
	}

	@Test
	fun aStatementWhoseTablesAreNotKnownIsLoggedAndMeetsNoTableCondition() {
		breakpoints.add(table = TableCondition(null, TableVerb.entries.toSet()))
		assertThat(onAppThread { hook.run("SELECT unknown") }.finishes()).isTrue()
		assertThat(logged).hasSize(1)

		breakpoints.add(regex("select"))
		onAppThread { hook.run("SELECT unknown") }

		assertThat(awaitPaused().single().access).isNull()
	}

	@Test
	fun theHookIsInstalledOnlyWhileABreakpointExists() {
		assertThat(hook.callback).isNull()
		val first = breakpoints.add(regex("a"))
		val second = breakpoints.add(regex("b"))

		assertThat(breakpoints.remove(first.id)).isTrue()
		assertThat(hook.callback).isNotNull()
		assertThat(breakpoints.remove(second.id)).isTrue()

		assertThat(hook.callback).isNull()
		assertThat(breakpoints.remove(second.id)).isFalse()
	}

	@Test
	fun aRemovedBreakpointPausesNothingMoreWhileAnotherRemains() {
		val removed = breakpoints.add(regex("insert"))
		breakpoints.add(regex("select"))

		breakpoints.remove(removed.id)

		assertThat(onAppThread { hook.run("INSERT INTO t VALUES (1)") }.finishes()).isTrue()
	}

	@Test
	fun removingABreakpointLeavesItsStatementPaused() {
		val breakpoint = breakpoints.add(regex("insert"))
		val app = onAppThread { hook.run("INSERT INTO t VALUES (1)") }
		val paused = awaitPaused().single()

		breakpoints.remove(breakpoint.id)

		app.join(50)
		assertThat(app.isAlive).isTrue()
		breakpoints.resume(paused.id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun oneStatementOrAllCanBeResumed() {
		breakpoints.add(regex("select"))
		val first = onAppThread { hook.run("SELECT 1") }
		val firstId = awaitPaused(1).single().id
		val second = onAppThread { hook.run("SELECT 2") }
		val third = onAppThread { hook.run("SELECT 3") }
		awaitPaused(3)

		breakpoints.resume(firstId)
		assertThat(first.finishes()).isTrue()
		assertThat(second.isAlive && third.isAlive).isTrue()

		assertThat(breakpoints.resumeAll()).isEqualTo(2)
		assertThat(second.finishes() && third.finishes()).isTrue()
	}

	@Test
	fun aStatementResumesByItselfOnlyWhenAsked() {
		breakpoints.add(regex("select"), autoResumeMs = 100)
		val start = System.nanoTime()

		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()

		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isAtLeast(100)
		assertThat(breakpoints.paused()).isEmpty()
	}

	@Test
	fun anInterruptDoesNotEndThePauseAndIsKeptForTheApp() {
		breakpoints.add(regex("select"))
		var interrupted = false
		val app =
			onAppThread {
				hook.run("SELECT 1")
				interrupted = Thread.currentThread().isInterrupted
			}
		val paused = awaitPaused().single()

		app.interrupt()
		app.join(50)
		assertThat(app.isAlive).isTrue()
		breakpoints.resume(paused.id)

		assertThat(app.finishes()).isTrue()
		assertThat(interrupted).isTrue()
	}

	@Test
	fun aLibrarysDatabaseIsLeftAloneUnlessAskedFor() {
		val workManager = "/data/user/0/app/no_backup/androidx.work.workdb"
		breakpoints.add(regex("select"))
		assertThat(onAppThread { hook.run("SELECT 1", database = workManager) }.finishes()).isTrue()

		breakpoints.add(regex("select"), includeLibraryDatabases = true)
		val app = onAppThread { hook.run("SELECT 1", database = workManager) }
		breakpoints.resume(awaitPaused().single().id)
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aPatternThatOverflowsTheStackDoesNotReachTheApp() {
		breakpoints.add(regex("(a|b)*c"))

		assertThat(onAppThread { hook.run("ab".repeat(200_000)) }.finishes()).isTrue()

		assertThat(logged.single()).isInstanceOf(StackOverflowError::class.java)
	}

	@Test
	fun aWaitingStatementIsStrandedWhileTheClientIsGone() {
		breakpoints.add(regex("select"))
		assertThat(prepared).isEqualTo(1)
		val app = onAppThread { hook.run("SELECT 1") }
		val paused = awaitPaused().single()
		assertThat(stranded).isEmpty()

		breakpoints.setClientLost(true)
		assertThat(stranded).containsExactly(true)
		breakpoints.setClientLost(false)
		assertThat(stranded).containsExactly(true, false).inOrder()

		assertThat(app.isAlive).isTrue()
		breakpoints.setClientLost(true)
		breakpoints.resume(paused.id)
		assertThat(stranded).containsExactly(true, false, true, false).inOrder()
		assertThat(app.finishes()).isTrue()
	}

	@Test
	fun aStatementThatResumesByItselfIsNotStranded() {
		breakpoints.add(regex("select"), autoResumeMs = 60_000)
		onAppThread { hook.run("SELECT 1") }
		awaitPaused()

		breakpoints.setClientLost(true)

		assertThat(stranded).isEmpty()
	}

	@Test
	fun whileTheClientIsGoneStatementsPauseOnlyIfOneIsStranded() {
		breakpoints.add(regex("select"))
		breakpoints.setClientLost(true)
		assertThat(onAppThread { hook.run("SELECT 1") }.finishes()).isTrue()

		breakpoints.setClientLost(false)
		onAppThread { hook.run("SELECT 2") }
		awaitPaused(1)
		breakpoints.setClientLost(true)
		onAppThread { hook.run("SELECT 3") }

		assertThat(awaitPaused(2)).hasSize(2)
	}

	// The unit tests have no requery on their class path, as an app with an older sqlite-android.aar lacks the hook.
	@Test
	fun anAppWhoseSqliteHasNoHookGetsAnErrorAndNoBreakpoint() {
		val breakpoints = StatementBreakpoints(RequeryStatementHook, { _, _ -> emptyList() })

		assertThrows(BreakpointsUnavailableException::class.java) { breakpoints.add(regex("select")) }

		assertThat(breakpoints.list()).isEmpty()
	}

	private fun saved(
		id: Long,
		pattern: String,
		enabled: Boolean = true,
	) = Breakpoint(id, regex(pattern), null, null, false, enabled = enabled)

	@Test
	fun aRestoredBreakpointPausesOnceAClientIsThere() {
		breakpoints.restore(listOf(saved(4, "select 1")))
		val app = onAppThread { hook.run("SELECT 1") }
		Thread.sleep(20)
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(app.isAlive).isTrue()

		breakpoints.clientSeen()

		assertThat(awaitPaused().single().breakpointId).isEqualTo(4)
		assertThat(prepared).isEqualTo(1)
		assertThat(breakpoints.add(regex("x")).id).isEqualTo(5)
	}

	@Test
	fun codeOnTheGoConnectingEndsTheWaitToo() {
		breakpoints.restore(listOf(saved(1, "select 1")))
		onAppThread { hook.run("SELECT 1") }

		breakpoints.setClientLost(false)

		awaitPaused()
	}

	@Test
	fun withoutAClientARestoredBreakpointDelaysTheAppOnceAndPausesNothing() {
		breakpoints.restore(listOf(saved(1, "select 1")))
		val app = onAppThread { hook.run("SELECT 1") }
		assertThat(app.finishes()).isTrue()

		val start = System.nanoTime()
		repeat(20) { hook.run("SELECT 1") }
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(200)
		assertThat(breakpoints.paused()).isEmpty()
		assertThat(logged).containsExactly(null)

		breakpoints.clientSeen()
		onAppThread { hook.run("SELECT 1") }
		awaitPaused()
	}

	@Test
	fun aStatementThatMatchesNoRestoredBreakpointDoesNotWait() {
		breakpoints.restore(listOf(saved(1, "select 2"), saved(2, "select 1", enabled = false)))
		val start = System.nanoTime()
		hook.run("SELECT 1")
		assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(150)
	}

	@Test
	fun aBreakpointThatIsOffPausesNothingAndTheHookGoesWithTheLastOneOn() {
		val a = breakpoints.add(regex("select 1"))
		val b = breakpoints.add(regex("select 2"))
		assertThat(breakpoints.setEnabled(a.id, false)!!.enabled).isFalse()
		hook.run("SELECT 1")
		assertThat(hook.callback).isNotNull()
		breakpoints.setEnabled(b.id, false)
		assertThat(hook.callback).isNull()
		assertThat(breakpoints.list()).hasSize(2)

		breakpoints.setEnabled(a.id, true)

		onAppThread { hook.run("SELECT 1") }
		awaitPaused()
		assertThat(breakpoints.setEnabled(99, true)).isNull()
	}

	@Test
	fun theDebuggerTurnsOffOnlyARestoredBreakpointAndDoesNotSaveThat() {
		breakpoints.restore(listOf(saved(1, "select 1")))
		breakpoints.setOffReason(1, "gone")
		assertThat(breakpoints.list().single().active).isFalse()
		assertThat(hook.callback).isNull()
		assertThat(saves).isEmpty()

		breakpoints.setOffReason(1, null)
		assertThat(hook.callback).isNotNull()

		breakpoints.setEnabled(1, true)
		breakpoints.setOffReason(1, "gone")
		assertThat(breakpoints.list().single().active).isTrue()
	}

	@Test
	fun eachChangeSavesTheWholeList() {
		val a = breakpoints.add(regex("a"))
		breakpoints.add(regex("b"))
		breakpoints.setEnabled(a.id, false)
		breakpoints.remove(a.id)

		assertThat(saves.map { list -> list.map { it.sqlPattern!!.pattern to it.enabled } })
			.containsExactly(
				listOf("a" to true),
				listOf("a" to true, "b" to true),
				listOf("a" to false, "b" to true),
				listOf("b" to true),
			).inOrder()
		assertThat(breakpoints.saved).isTrue()
	}

	@Test
	fun aBreakpointThatCannotBeSavedStillPauses() {
		diskFull = true
		breakpoints.add(regex("select 1"))
		assertThat(breakpoints.saved).isFalse()
		onAppThread { hook.run("SELECT 1") }
		awaitPaused()

		diskFull = false
		breakpoints.add(regex("b"))
		assertThat(breakpoints.saved).isTrue()
	}

	@Test
	fun withoutAHookTheRestoredBreakpointsAreOffAndSayWhy() {
		val old =
			StatementBreakpoints(
				object : StatementHook {
					override fun install(callback: StatementCallback?) {
						val cause = NoClassDefFoundError()
						throw BreakpointsUnavailableException("no hook", cause)
					}
				},
				{ _, _ -> emptyList() },
			)
		old.restore(listOf(saved(1, "a")))
		old.setOffReason(1, null)

		assertThat(old.list().single().offReason).isEqualTo("no hook")
		assertThat(old.list().single().enabled).isTrue()
	}

	@Test(timeout = 20_000)
	fun theArrayIsReadOncePerPauseAndNotForWhatOnlyRunsOrIsRecorded() {
		val asked = CopyOnWriteArrayList<String>()
		val array = StatementArray(1, 0, emptyList())
		lateinit var breakpoints: StatementBreakpoints
		breakpoints =
			StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = { sql ->
				asked += sql
				// What an app's type converter can do. It must not pause: nobody could resume this one.
				hook.run("SELECT foo")
				array
			})
		breakpoints.add(Regex("foo"))
		hook.run("INSERT INTO bar")
		assertThat(asked).isEmpty()

		val app = thread(isDaemon = true) { hook.run("INSERT INTO foo") }
		while (breakpoints.paused().isEmpty()) Thread.sleep(2)
		assertThat(breakpoints.paused().single().array).isSameInstanceAs(array)
		breakpoints.resume(breakpoints.paused().single().id, record = true, stopAfter = true)
		while (breakpoints.paused().isEmpty()) Thread.sleep(2)
		assertThat(breakpoints.paused().single().array).isSameInstanceAs(array)
		breakpoints.resumeAll()
		app.join()
		assertThat(asked).containsExactly("INSERT INTO foo")
		assertThat(
			breakpoints
				.recorded()
				.statements
				.single()
				.array,
		).isNull()

		asked.clear()
		breakpoints.list().forEach { breakpoints.remove(it.id) }
		breakpoints.add(Regex("foo"), recordIfWriteLocked = true)
		locks.state = WRITING
		hook.run("INSERT INTO foo")
		assertThat(asked).isEmpty()
		assertThat(breakpoints.recorded().statements).hasSize(2)

		breakpoints.list().forEach { breakpoints.remove(it.id) }
		locks.state = TransactionState()
		breakpoints.add(Regex("foo"), slowerThanMs = 0)
		hook.running = { Thread.sleep(5) }
		val slow = thread(isDaemon = true) { hook.run("INSERT INTO foo") }
		while (breakpoints.paused().isEmpty()) Thread.sleep(2)
		assertThat(breakpoints.paused().single().array).isSameInstanceAs(array)
		breakpoints.resumeAll()
		slow.join()
		assertThat(asked).containsExactly("INSERT INTO foo")
	}

	@Test(timeout = 20_000)
	fun theArrayIsNotReadIfCodeOnTheGoIsGone() {
		val asked = CopyOnWriteArrayList<String>()
		val breakpoints =
			StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = {
				asked += it
				null
			})
		breakpoints.add(Regex("foo"))
		breakpoints.add(Regex("bar"), slowerThanMs = 0)
		hook.running = { Thread.sleep(5) }
		breakpoints.setClientLost(true)
		hook.run("INSERT INTO foo")
		hook.run("INSERT INTO bar")
		assertThat(asked).isEmpty()

		breakpoints.setClientLost(false)
		for (table in listOf("foo", "bar")) {
			val app = thread(isDaemon = true) { hook.run("INSERT INTO $table") }
			while (breakpoints.paused().isEmpty()) Thread.sleep(2)
			breakpoints.resumeAll()
			app.join()
		}
		assertThat(asked).containsExactly("INSERT INTO foo", "INSERT INTO bar").inOrder()
	}

	@Test(timeout = 20_000)
	fun anArrayThatCannotBeReadDoesNotStopThePause() {
		val logged = CopyOnWriteArrayList<String>()
		val breakpoints =
			StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, log = { m, _ -> logged += m }, statementArray = {
				throw StackOverflowError()
			})
		breakpoints.add(Regex("foo"))
		repeat(2) {
			val app = thread(isDaemon = true) { hook.run("INSERT INTO foo") }
			while (breakpoints.paused().isEmpty()) Thread.sleep(2)
			assertThat(breakpoints.paused().single().array).isNull()
			breakpoints.resumeAll()
			app.join()
		}
		assertThat(logged).hasSize(1)
	}

	private val applied = CopyOnWriteArrayList<Pair<List<Any?>, Boolean>>()

	private fun editable(vararg values: String) =
		StatementArray(values.size, 0, values.mapIndexed { i, v -> StatementArray.Row(i, listOf(v), i + 1) }, store = { array, ran ->
			applied += array.remaining(ran).map { it.values.single() } to ran
		})

	private fun rows(vararg values: String) = values.map { StatementArray.Row(0, listOf(it)) }

	private fun StatementBreakpoints.awaitPause(): PausedStatement {
		while (paused().isEmpty()) Thread.sleep(2)
		return paused().single()
	}

	@Test(timeout = 20_000)
	fun anEditedArrayGivesTheStatementItsFirstRow() {
		val array = editable("a", "b")
		val breakpoints = StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = { array })
		breakpoints.add(Regex("foo"))
		var app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		val id = breakpoints.awaitPause().id
		val edited = breakpoints.editArray(id, array, ran = false, rows("b", "x"))!!
		assertThat(edited.args).containsExactly("b")
		assertThat(edited.editedArgs).containsExactly(0)
		assertThat(edited.array!!.edited).isTrue()
		assertWithMessage("of an array that has changed").that(breakpoints.editArray(id, array, ran = false, rows("z"))).isNull()

		// The row and the statement stay the same
		assertThat(
			breakpoints
				.edit(id, mapOf(0 to "c"))!!
				.array!!
				.remaining(false)
				.map { it.values.single() },
		).containsExactly("c", "x").inOrder()
		val reset = breakpoints.edit(id, emptyMap(), reset = true)!!
		assertThat(reset.args).containsExactly("a")
		assertThat(reset.array!!.edited).isFalse()

		breakpoints.editArray(id, reset.array, ran = false, rows("a", "y"))
		assertThat(breakpoints.paused().single().editedArgs).isEmpty()
		breakpoints.resume(id, stopAfter = true)
		breakpoints.awaitPause()
		assertThat(hook.ranWith).asList().containsExactly("a")
		assertThat(applied).containsExactly(listOf("a", "y") to false)

		// Once more, now that it has run
		val ended = breakpoints.paused().single()
		assertWithMessage("rows from before it ran").that(breakpoints.editArray(id, ended.array!!, ran = false, rows("a", "y"))).isNull()
		breakpoints.editArray(id, ended.array, ran = true, rows("q"))
		assertThat(breakpoints.resetArray(id)!!.array).isSameInstanceAs(ended.array)
		breakpoints.editArray(id, ended.array, ran = true, rows("z"))
		assertThat(breakpoints.paused().single().args).containsExactly("a")
		breakpoints.resume(id)
		app.join()
		assertThat(applied).containsExactly(listOf("a", "y") to false, listOf("z") to true).inOrder()

		// Without an edit nothing is stored
		applied.clear()
		app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		breakpoints.awaitPause()
		breakpoints.resumeAll()
		app.join()
		assertThat(applied).isEmpty()
	}

	@Test(timeout = 20_000)
	fun theArrayOfAContentProviderIsReadAgainOnceTheStatementRan() {
		val origin = StatementArray.Origin("bulkInsert", listOf("name"))
		val arrays =
			List(2) { n ->
				val rows = List(2 + n) { StatementArray.Row(it, listOf("$n"), it + 1) }
				val store = { array: StatementArray, ran: Boolean -> applied += array.remaining(ran).map { it.values } to ran }
				StatementArray(rows.size, 0, rows, store = store, origin = origin)
			}
		val reads = arrays.iterator()
		val breakpoints = StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = { reads.next() })
		breakpoints.add(Regex("foo"))
		val app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		val id = breakpoints.awaitPause().id
		val edited = breakpoints.editArray(id, arrays[0], ran = false, rows("b", "c"))!!
		assertThat(edited.args).containsExactly("a")
		breakpoints.resume(id, stopAfter = true)
		assertThat(breakpoints.awaitPause().array).isSameInstanceAs(arrays[1])
		breakpoints.resume(id)
		app.join()
		assertThat(applied).hasSize(1)
	}

	@Test
	fun aStatementAfterTheLastItemOfAnEditedArrayOfAContentProviderRuns() {
		val origin = StatementArray.Origin("bulkInsert", listOf("name"))
		assertThat(StatementArray(1, null, emptyList(), edited = true).skips).isTrue()
		assertThat(StatementArray(1, null, emptyList(), edited = true, origin = origin).skips).isFalse()
	}

	@Test(timeout = 20_000)
	fun aStatementWithoutARowLeftDoesNotRun() {
		val array = editable("a")
		val breakpoints = StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = { array })
		breakpoints.add(Regex("foo"))
		var thrown: Throwable? = null
		val app = thread(isDaemon = true) { thrown = runCatching { hook.run("INSERT INTO foo VALUES(?)", "a") }.exceptionOrNull() }
		val id = breakpoints.awaitPause().id
		breakpoints.editArray(id, array, ran = false, emptyList())
		breakpoints.resume(id, record = true, stopAfter = true)
		app.join()
		assertThat(thrown).isInstanceOf(RoomArrayPlan.Skipped::class.java)
		assertThat(applied).containsExactly(emptyList<Any?>() to false)
		assertThat(hook.ranWith).isNull()
		assertThat(breakpoints.recorded().statements).isEmpty()
	}

	@Test(timeout = 20_000)
	fun anArrayThatCannotBeStoredLeavesTheAppItsOwn() {
		val logged = CopyOnWriteArrayList<String>()
		val array = StatementArray(1, 0, listOf(StatementArray.Row(0, listOf("a"), 1)), store = { _, _ -> error("no") })
		val breakpoints =
			StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, log = { m, _ -> logged += m }, statementArray = { array })
		breakpoints.add(Regex("foo"))
		val app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		val id = breakpoints.awaitPause().id
		breakpoints.editArray(id, array, ran = false, emptyList())
		breakpoints.resume(id)
		app.join()
		assertThat(hook.ranWith).asList().containsExactly("a")
		assertThat(logged).hasSize(1)
	}

	@Test(timeout = 20_000)
	fun anArrayIsNotEditedOnceItsStatementFailedOrIfItCannotBe() {
		var array = editable("a", "b")
		val breakpoints = StatementBreakpoints(hook, { _, _ -> emptyList() }, locks = locks, statementArray = { array })
		breakpoints.add(Regex("foo"), onlyIfFailed = true)
		hook.outcome = StatementOutcome(null, 0, "constraint")
		var app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		var id = breakpoints.awaitPause().id
		assertThrows(IllegalStateException::class.java) { breakpoints.editArray(id, array, ran = true, rows("b")) }
		breakpoints.resumeAll()
		app.join()

		hook.outcome = StatementOutcome(null, 0, null)
		array = StatementArray(1, 0, listOf(StatementArray.Row(0, listOf("a"))))
		breakpoints.add(Regex("foo"))
		app = thread(isDaemon = true) { hook.run("INSERT INTO foo VALUES(?)", "a") }
		id = breakpoints.awaitPause().id
		assertThrows(IllegalStateException::class.java) { breakpoints.editArray(id, array, ran = false, rows("b")) }
		breakpoints.resumeAll()
		app.join()
		assertThat(applied).isEmpty()
	}
}
