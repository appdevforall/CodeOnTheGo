package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class StatementBreakpointsTest {
	private class FakeHook : StatementHook {
		@Volatile var callback: ((String, String, Array<Any?>?, Long) -> Unit)? = null

		override fun install(callback: ((database: String, sql: String, args: Array<Any?>?, sqlite3: Long) -> Unit)?) {
			this.callback = callback
		}

		/** What the app does: a statement runs once the hook, if any, returns. */
		fun run(
			sql: String,
			vararg args: Any?,
			database: String = "/data/a.db",
		) {
			callback?.invoke(database, sql, arrayOf(*args), 42L)
		}
	}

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
	private val breakpoints =
		StatementBreakpoints(
			hook,
			tableAccess = { sqlite3, sql ->
				asked += sql
				check(sqlite3 == 42L)
				accesses.getValue(sql)
			},
			onMainThread = { false },
			clock = { 7 },
			log = { _, t -> logged += t },
			strandedListener = listener,
			save = {
				if (diskFull) throw IOException("full")
				saves += it
			},
			clientWaitMs = 200,
		)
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
		assertThat(pausesAt(update, TableCondition(null, both, regex(".*")))).isEqualTo(id)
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
	) = Breakpoint(id, regex(pattern), null, null, false, enabled)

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
					override fun install(callback: ((database: String, sql: String, args: Array<Any?>?, sqlite3: Long) -> Unit)?): Unit =
						throw BreakpointsUnavailableException("no hook", NoClassDefFoundError())
				},
				{ _, _ -> emptyList() },
			)
		old.restore(listOf(saved(1, "a")))
		old.setOffReason(1, null)

		assertThat(old.list().single().offReason).isEqualTo("no hook")
		assertThat(old.list().single().enabled).isTrue()
	}
}
