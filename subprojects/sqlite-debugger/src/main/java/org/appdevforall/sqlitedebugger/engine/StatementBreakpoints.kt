package org.appdevforall.sqlitedebugger.engine

import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** What it throws goes to the app in place of the statement's result. */
interface StatementCallback {
	/** Gets a statement's values and returns those to run it with: the same array, or another of that length. */
	fun before(
		database: String,
		sql: String,
		args: Array<Any?>?,
		sqlite3: Long,
	): Array<Any?>?

	/** The statement that [before] let run on this connection has ended. */
	fun after(
		sqlite3: Long,
		outcome: StatementOutcome,
	)

	/** SQLite could not compile a statement, so [before] is not called for it. [error] is the exception the app gets, as text. */
	fun notCompiled(
		database: String,
		sql: String,
		sqlite3: Long,
		error: String,
	)
}

enum class ResultKind {
	/** The number the app asked for, as the first column of the first row. */
	VALUE,

	/** After a statement that is no INSERT, UPDATE or DELETE, the count of an earlier one: use [StatementOutcome.changedRows]. */
	CHANGED_ROWS,

	/** -1 if none was inserted. */
	INSERTED_ROW_ID,

	/** How many a query has. */
	ROWS,
}

data class StatementOutcome(
	/** What [result] is; null if the statement gave no number. */
	val kind: ResultKind?,
	val result: Long,
	/** The exception the app gets, as text; null if the statement worked. */
	val error: String?,
	/** How many rows the statement inserted, updated or deleted, whatever [kind] is; null for any other, and if it failed. */
	val changedRows: Long? = null,
) {
	/** How many rows it changed or, for a query, has; null if it is neither, or they were not counted. */
	val rows get() = if (error != null) null else changedRows ?: result.takeIf { kind == ResultKind.ROWS }
}

/** Calls back before and after each statement the app runs, on the app's thread, while a callback is installed. */
interface StatementHook {
	/**
	 * Replaces the callback; null stops the calls.
	 *
	 * @throws BreakpointsUnavailableException if the app's SQLite cannot call back.
	 */
	fun install(callback: StatementCallback?)
}

class BreakpointsUnavailableException(
	message: String,
	cause: Throwable,
) : Exception(message, cause)

/** What a statement does to a table. In the order of `SQLITEDBG_VERB_` in sqlitedbg.h. */
enum class TableVerb {
	/** A SELECT at any depth, or the rows an UPDATE or DELETE looks up: SQLite does not tell them apart. */
	READ,
	INSERT,
	UPDATE,
	DELETE,
	CREATE,
	DROP,
	ALTER,
}

data class TableAccess(
	val verb: TableVerb,
	val table: String,
	/** For [TableVerb.READ] and [TableVerb.UPDATE]; null for a read of no column in particular, as count(*). */
	val column: String?,
	/** The view, trigger or WITH name whose SQL uses the table, or null. */
	val within: String?,
)

/** The column a bound value is stored in or compared with. */
data class ParameterColumn(
	/** Null if the column is a subquery's or a WITH name's. */
	val table: String?,
	val column: String,
)

/** A step of a query plan, as a row of EXPLAIN QUERY PLAN. */
data class PlanStep(
	val id: Int,
	/** The [id] of the step this one is part of; 0 for none. */
	val parent: Int,
	val detail: String,
)

/** How SQLite parsed a statement and how it will run it. */
data class StatementExplanation(
	/** Null for a statement that has none, such as a PRAGMA, and with some [error]s. */
	val tree: String?,
	/** Empty too if there is nothing to choose, as for an INSERT of values. */
	val plan: List<PlanStep>,
	/** Why SQLite cannot compile the statement, which the app is about to be told too, or why the tree or the plan is missing. */
	val error: String?,
) {
	companion object {
		/** A statement of a few lines has 1 to 5 KiB. */
		const val MAX_TREE_BYTES = 64 * 1024
	}
}

/** True of a statement if one of the tables it uses meets every part. */
data class TableCondition(
	/** Must match the table's whole name; null for any table. */
	val name: Regex?,
	val verbs: Set<TableVerb>,
	/** Must match the whole name of a column read or updated; null for any, and for none. */
	val column: Regex? = null,
) {
	fun accepts(access: TableAccess) =
		access.verb in verbs && name?.matches(access.table) != false && (column == null || access.column?.let(column::matches) == true)

	companion object {
		/** The verbs SQLite names a column for; the others concern whole rows or the table. */
		val COLUMN_VERBS = setOf(TableVerb.READ, TableVerb.UPDATE)
	}
}

/** A statement must meet every condition that is not null. */
data class Breakpoint(
	/** Never that of another breakpoint in the list; kept when it is saved. */
	val id: Long,
	/** Matched anywhere in the statement's text as the app wrote it, ignoring case. */
	val sqlPattern: Regex?,
	val table: TableCondition?,
	/** Resume a statement by itself after this long; null waits until it is resumed. */
	val autoResumeMs: Long?,
	/** Also stop in databases a library owns ([StatementBreakpoints.LIBRARY_DATABASES]). */
	val includeLibraryDatabases: Boolean,
	/** Only record a statement whose transaction holds the write lock, instead of pausing it. */
	val recordIfWriteLocked: Boolean = false,
	/** The user's choice. */
	val enabled: Boolean = true,
	/** Why the debugger turned it off, or null. Not saved if [enabled]: the next process tries again. */
	val offReason: String? = null,
	/** Saved by an earlier process, so its names have not been checked in this one. */
	val restored: Boolean = false,
	/** Stop a statement only after it ran, and only if that took longer than this. */
	val slowerThanMs: Long? = null,
	/** Stop a statement only after it failed, or could not be compiled. */
	val onlyIfFailed: Boolean = false,
	/** Stop a statement only after it ran, and only if its [StatementOutcome.rows] are in this range. */
	val rows: LongRange? = null,
	/** Let a statement run, and stop at the COMMIT of its transaction instead. */
	val atCommit: Boolean = false,
	/** Must be true for the values the app binds. */
	val expression: StatementExpression? = null,
	/** The same, in JavaScript. */
	val javaScript: JavaScriptCondition? = null,
	/** How long [expression] and [javaScript] may each take for a statement; 0 for no limit. */
	val conditionLimitMs: Int = DEFAULT_CONDITION_LIMIT_MS,
) {
	companion object {
		const val DEFAULT_CONDITION_LIMIT_MS = 1_000
	}

	val active get() = enabled && offReason == null

	/** Whether how a statement ran decides if it stops; else it stops before it runs. */
	val stopsAfterwards get() = slowerThanMs != null || onlyIfFailed || rows != null

	/** Whether it stops a statement that meets it before that runs. */
	val stopsBefore get() = !stopsAfterwards && !atCommit

	/** For one that [stopsAfterwards]. */
	fun accepts(
		outcome: StatementOutcome,
		ranMs: Long,
	) = (slowerThanMs == null || ranMs > slowerThanMs) &&
		(!onlyIfFailed || outcome.error != null) &&
		(rows == null || outcome.rows?.let { it in rows } == true)
}

data class PausedStatement(
	/** Unique within the process, never reused. The same when the statement stops again after it ran. */
	val id: Long,
	val breakpointId: Long,
	/** What met the breakpoint's table condition; null if it has none. Its column is null if the condition has none. */
	val access: TableAccess?,
	val database: String,
	val sql: String,
	val args: List<Any?>,
	val threadName: String,
	val onMainThread: Boolean,
	/** Or when it was recorded. */
	val pausedAtMs: Long,
	/** When it paused. */
	val transaction: TransactionState = TransactionState(),
	/** How many values the app bound: [args] of a recorded statement can hold fewer. */
	val argCount: Int = args.size,
	/** The indexes of the [args] that were cut short. */
	val cutArgs: Set<Int> = emptySet(),
	/** For each of [args], or fewer. Null where SQLite names none; empty if it cannot tell. */
	val argColumns: List<ParameterColumn?> = emptyList(),
	/** The indexes of the [args] that are the user's and not the app's. */
	val editedArgs: Set<Int> = emptySet(),
	/** Null if it was recorded. */
	val explanation: StatementExplanation? = null,
	/** Null if it has not run yet, or was recorded before it did. Has an error if it could not be compiled. */
	val outcome: StatementOutcome? = null,
	/** How long it ran; 0 without an [outcome]. */
	val ranMs: Long = 0,
	/** It has changed something that the user can still undo. */
	val canUndo: Boolean = false,
	/** The user undid it as it was recorded. */
	val undone: Boolean = false,
	/** The array that this statement stores one item of; null if there is none, it is not known, or the statement was recorded. */
	val array: StatementArray? = null,
	/** What SQLite logged as it compiled and ran it, the last few ([SqliteMessages]). */
	val messages: List<String> = emptyList(),
) {
	/** Room ends its call at the first statement that fails. A content provider can go on. */
	val arrayEditable get() = array?.editable == true && (outcome?.error == null || array.hasGiven(ran = false))

	/** With [edits], by index, in place of the app's values [appArgs]. */
	fun withEdits(
		appArgs: List<Any?>,
		edits: Map<Int, Any?>,
	) = copy(args = appArgs.mapIndexed { i, arg -> if (i in edits) edits[i] else arg }, editedArgs = edits.keys)

	/** A copy to keep, without the app's own objects and at most [MAX_RECORDED_CHARS] of the text and of the values. */
	fun recorded(): PausedStatement {
		var left = MAX_RECORDED_CHARS
		val cut = mutableSetOf<Int>()
		val kept =
			args.take(MAX_RECORDED_ARGS).mapIndexed { i, arg ->
				when (arg) {
					null, is Number, is Boolean -> {
						arg
					}

					is ByteArray -> {
						if (arg.size > left) cut += i
						arg.copyOf(minOf(arg.size, left)).also { left -= it.size }
					}

					else -> {
						val text = arg.toString()
						if (text.length > left) cut += i
						text.take(left).also { left -= it.length }
					}
				}
			}
		return copy(
			sql = sql.take(MAX_RECORDED_CHARS),
			args = kept,
			cutArgs = cut,
			argColumns = argColumns.take(MAX_RECORDED_ARGS),
			editedArgs = editedArgs.filterTo(mutableSetOf()) { it < MAX_RECORDED_ARGS },
			explanation = null,
			array = null,
			canUndo = false,
			outcome = outcome?.copy(error = outcome.error?.take(MAX_RECORDED_CHARS)),
		)
	}

	companion object {
		const val MAX_RECORDED_CHARS = 8192
		const val MAX_RECORDED_ARGS = 1000
	}
}

/** Told when a statement waits that nobody can resume: Code on the Go, which sets and resumes them, is gone. */
interface StrandedListener {
	/** A first breakpoint was set, so that may come. Allocate now what [onStranded] needs. */
	fun prepare()

	/** Called on each change, on any thread, with a lock held: hand the work to another thread. */
	fun onStranded(stranded: Boolean)
}

/**
 * Breakpoints on the app's statements, by their text and the tables they use (ADFA-7872). A statement that matches one waits, on the
 * app's own thread and before it starts, until it is resumed or made to fail. Resumed, the app sees only that time
 * has passed, unless the user changed the statement's values ([edit]). It can also stop once more after it ran ([resume]),
 * or stop only then, if it took long, failed or had so many rows ([Breakpoint.stopsAfterwards]), or at the COMMIT of its
 * transaction ([Breakpoint.atCommit]). While it waits the user can run SQL on its connection ([runSql]).
 *
 * The hook is installed only while a breakpoint is on, so an app without one pays nothing.
 *
 * While Code on the Go is gone ([setClientLost]), a statement that was already waiting leaves the app stranded, unless
 * it resumes by itself. If none was, matching statements run without a pause, since nobody could resume them. The same
 * goes for saved breakpoints ([restore]) until something is known to be there, for which the first match waits a little.
 *
 * A pause inside a transaction can keep a database locked. Statements that share the connection wait for it anyway;
 * those on the app's other connections are made to wait too, rather than fail with "database is locked" ([AppLocks]).
 */
class StatementBreakpoints(
	private val hook: StatementHook,
	/** The tables a statement uses, asked on the app's thread with its connection (a `sqlite3*`). */
	private val tableAccess: (sqlite3: Long, sql: String) -> List<TableAccess>,
	/** The columns of a statement's first parameters, asked the same way ([PausedStatement.argColumns]). */
	private val parameterColumns: (sqlite3: Long, sql: String, count: Int) -> List<ParameterColumn?> = { _, _, _ -> emptyList() },
	/** How SQLite parses and would run a statement, asked the same way. */
	private val explainStatement: (
		sqlite3: Long,
		sql: String,
	) -> StatementExplanation = { _, _ -> StatementExplanation(null, emptyList(), null) },
	/** [StatementOutcome.changedRows] of the statement that has just worked, asked the same way. */
	private val changedRows: (sqlite3: Long, sql: String) -> Long? = { _, _ -> null },
	private val onMainThread: () -> Boolean = { false },
	private val clock: () -> Long = System::currentTimeMillis,
	private val log: (String, Throwable?) -> Unit = { _, _ -> },
	private val strandedListener: StrandedListener? = null,
	/** Told when a condition takes too long; called on any thread, the app's included, so it must not wait. */
	private val conditionNotice: (ConditionNotice) -> Unit = {},
	/** Stores the list for the next process. Called after each change, on the thread that made it. */
	private val save: (List<Breakpoint>) -> Unit = {},
	private val clientWaitMs: Long = CLIENT_WAIT_MS,
	private val locks: AppLocks = NativeAppLocks,
	/** The array that the statement about to pause stores an item of, asked on the app's thread. Can run the app's own code. */
	private val statementArray: (sql: String) -> StatementArray? = { RoomArrayReader.current(it) ?: ContentArrayReader.current() },
	private val transactionSql: TransactionSql = NativeTransactionSql,
	private val expressions: ExpressionSql = NativeExpressionSql,
	private val javaScript: JavaScript = QuickJs,
	private val scriptIo: ScriptIo = ScriptIo { File("") },
	private val messages: SqliteMessages? = null,
) {
	private class Pause(
		var statement: PausedStatement,
		val autoResumeMs: Long?,
		val sqlite3: Long,
	) {
		/** What the paused thread is to do; [RESUME] ends the pause. */
		val work = LinkedBlockingQueue<Runnable>()
		val appArgs = statement.args
		val appArray = statement.array

		/** Values to use in place of [appArgs], by index. */
		var edits: Map<Int, Any?> = emptyMap()

		/** Makes what the statement throws instead of running; null lets it run. */
		var failure: (() -> RuntimeException)? = null

		/** Roll the transaction back first. */
		var aborts = false

		/** SQLite has undone the statement because of the user's SQL, so the app must not be told that it worked. */
		var lost = false

		/** Take back what the statement changed, if it can be ([PausedStatement.canUndo]). */
		var undoes = false
	}

	/** SQL of the user's for the paused thread. */
	private class SqlTask(
		block: () -> TransactionResult,
	) : Runnable {
		// Not FutureTask.cancel for this, which also succeeds once it runs.
		private val taken = AtomicBoolean()
		val result = FutureTask(block)

		override fun run() {
			if (taken.compareAndSet(false, true)) result.run()
		}

		/** Returns false if it has started. */
		fun cancel() = taken.compareAndSet(false, true) && result.cancel(false)
	}

	private class Run(
		val statement: PausedStatement,
		val autoResumeMs: Long?,
	)

	private class Match(
		val breakpoint: Breakpoint,
		/** What met the breakpoint's table condition, if it has one. */
		val access: TableAccess?,
	)

	/** The transaction of a connection that a BEGIN began. */
	private class Transaction {
		/** The [Breakpoint.atCommit] breakpoints that its statements met, each with the first that did. */
		val matches = mutableListOf<Match>()
	}

	/** SQLite rolled the app's transaction back because of the user's SQL. The app is told when the statement is resumed. */
	class TransactionLostException(
		cause: Throwable?,
	) : Exception(cause?.message, cause)

	/** What breakpoints can ask about a statement, each asked for at most once, and only if one gets as far as that condition. */
	private inner class Facts(
		val database: String,
		val sql: String,
		val args: List<Any?>,
		val sqlite3: Long,
	) {
		val accesses by lazy(LazyThreadSafetyMode.NONE) { tablesOf(sql, sqlite3) }
		val columns by lazy(LazyThreadSafetyMode.NONE) { columnsOf(sql, sqlite3, args.size) }
	}

	/** A statement as it starts to run, for [afterStatement]. */
	private class Started(
		/** With id 0 if it did not pause before. */
		val statement: PausedStatement,
		/** Those that may stop it when it ends ([Breakpoint.stopsAfterwards]). */
		val later: List<Match>,
		/** [AppLocks.waitedOutMs] then. */
		val waitedOutMs: Long,
		/** [AppLocks.beginUndo] has worked for it, or may yet, so its end must not be missed. */
		@Volatile var undo: Boolean,
	) {
		/** How many statements run now inside this one, as from an SQL function of the app's. Used only on its thread. */
		var nested = 0
		val ns = System.nanoTime()
	}

	/** Set at the first statement whose tables SQLite did not tell, or an app's every statement could be logged. */
	@Volatile private var tablesFailed = false

	/** The same for [parameterColumns]. */
	@Volatile private var columnsFailed = false

	/** The same for [statementArray]. */
	@Volatile private var arrayFailed = false

	/** The same for [changedRows]. */
	@Volatile private var changesFailed = false

	/** The same for [AppLocks]. */
	@Volatile private var locksFailed = false

	/** By breakpoint: why its expression or JavaScript could not be evaluated for a statement, the last time that happened. */
	private val expressionErrors = ConcurrentHashMap<Long, String>()

	/** By breakpoint: what its JavaScript logged last. */
	private val scriptLogs = ConcurrentHashMap<Long, ArrayDeque<String>>()

	private val conditionRuns = ConditionRuns(::turnOff, conditionNotice)

	/** Guards every change below. The app's threads read [breakpoints] without it. */
	private val lock = Any()

	@Volatile private var breakpoints: List<Breakpoint> = emptyList()
	private val pauses = LinkedHashMap<Long, Pause>()
	private var nextBreakpointId = 1L
	private var nextPauseId = 1L
	private var clientLost = false
	private var hookInstalled = false

	/** The connections whose transaction was aborted and is not known to have ended, with the id of the thread that used it. */
	@Volatile private var aborted: Map<Long, Long> = emptyMap()

	/** The statements that run now and stop when they end, by their connection. */
	@Volatile private var running: Map<Long, Run> = emptyMap()

	/** By their connection: the statements that run now and are in [running] or meet a breakpoint that [Breakpoint.stopsAfterwards]. */
	private val started = ConcurrentHashMap<Long, Started>()

	/**
	 * By their connection, those that began while a breakpoint with [Breakpoint.atCommit] was on; [NO_TRANSACTION] once it is over. A connection not in it
	 * can still have a list of [AppLocks.trackChanges] from before.
	 */
	private val transactions = ConcurrentHashMap<Long, Transaction>()
	private val recorded = ArrayDeque<PausedStatement>()
	private var recordedDropped = 0L

	/**
	 * True on a thread while [statementArray], [transactionSql] or [expressions] runs: a statement of the app's type converters or SQL functions
	 * then runs as without breakpoints.
	 */
	private val debuggerWorks = ThreadLocal<Boolean>()

	/** Open once Code on the Go or another client has been heard from in this process. */
	private val clientKnown = CountDownLatch(1)

	/** In System.nanoTime(): until when a statement waits for [clientKnown]; null without [restore]. */
	@Volatile private var clientDeadline: Long? = null
	private var clientMissed = false

	/** Guards [save], and is never held by the app's threads: the disk can be slow. */
	private val saveLock = Any()

	/** Whether the last [save] worked. */
	@Volatile var saved = true
		private set
	private var stranded = false

	/** @throws BreakpointsUnavailableException if the app's SQLite has no hook for them. */
	fun add(
		sqlPattern: Regex? = null,
		table: TableCondition? = null,
		autoResumeMs: Long? = null,
		includeLibraryDatabases: Boolean = false,
		recordIfWriteLocked: Boolean = false,
		slowerThanMs: Long? = null,
		onlyIfFailed: Boolean = false,
		rows: LongRange? = null,
		atCommit: Boolean = false,
		expression: StatementExpression? = null,
		javaScript: JavaScriptCondition? = null,
		conditionLimitMs: Int = Breakpoint.DEFAULT_CONDITION_LIMIT_MS,
	): Breakpoint =
		synchronized(lock) {
			val added =
				Breakpoint(
					nextBreakpointId,
					sqlPattern,
					table,
					autoResumeMs,
					includeLibraryDatabases,
					recordIfWriteLocked,
					slowerThanMs = slowerThanMs,
					onlyIfFailed = onlyIfFailed,
					rows = rows,
					atCommit = atCommit,
					expression = expression,
					javaScript = javaScript,
					conditionLimitMs = conditionLimitMs,
				)
			replace(breakpoints + added)
			nextBreakpointId++
			added
		}.also { save() }

	/** Statements it has paused stay paused; its condition is ended if it runs. Returns false if there is no such breakpoint. */
	fun remove(id: Long): Boolean {
		synchronized(lock) {
			val left = breakpoints.filterNot { it.id == id }
			if (left.size == breakpoints.size) return false
			replace(left)
		}
		conditionRuns.stop(id)
		expressionErrors.remove(id)
		scriptLogs.remove(id)
		save()
		return true
	}

	/**
	 * Turns a breakpoint on or off, by the user's choice, which ends [Breakpoint.offReason] and [Breakpoint.restored].
	 * Statements it has paused stay paused; its condition is ended if it runs and this turns it off. Returns null if there is no such
	 * breakpoint.
	 *
	 * @throws BreakpointsUnavailableException as [add] does.
	 */
	fun setEnabled(
		id: Long,
		enabled: Boolean,
	): Breakpoint? =
		change(id) { it.copy(enabled = enabled, offReason = null, restored = false) }?.also {
			if (!enabled) conditionRuns.stop(id)
			expressionErrors.remove(id)
			save()
		}

	/**
	 * Why a breakpoint's [Breakpoint.expression] or [Breakpoint.javaScript] could not be evaluated for a statement, which then ran without a pause; null if that has not
	 * happened. Another connection can lack a function that the app registered on this one.
	 */
	fun expressionError(id: Long): String? = expressionErrors[id]

	/** What a breakpoint's JavaScript has written with `log`, at most the last [MAX_SCRIPT_LOG] lines. */
	fun scriptLog(id: Long): List<String> = scriptLogs[id]?.let { synchronized(it) { it.toList() } }.orEmpty()

	/** A breakpoint's condition that runs now, or null. */
	fun runningCondition(id: Long): RunningCondition? = conditionRuns.running(id)

	/** Turns a [Breakpoint.restored] breakpoint off for this process, or with null back on. Anything else is left alone. */
	fun setOffReason(
		id: Long,
		reason: String?,
	) {
		change(id) { if (it.restored && it.enabled) it.copy(offReason = reason) else it }
	}

	/**
	 * Takes the breakpoints an earlier process saved. Call it before the app's first statement and before any other
	 * function. If the app's SQLite has no hook they are all off, and say so.
	 */
	fun restore(saved: List<Breakpoint>) {
		if (saved.isEmpty()) return
		synchronized(lock) {
			nextBreakpointId = saved.maxOf { it.id } + 1
			clientDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clientWaitMs)
			try {
				replace(saved.map { it.copy(restored = true) })
			} catch (e: BreakpointsUnavailableException) {
				log("the saved breakpoints are off", e)
				breakpoints = saved.map { it.copy(offReason = e.message) }
			}
		}
	}

	private fun change(
		id: Long,
		block: (Breakpoint) -> Breakpoint,
	): Breakpoint? =
		synchronized(lock) {
			val old = breakpoints.find { it.id == id } ?: return null
			val new = block(old)
			if (new != old) replace(breakpoints.map { if (it.id == id) new else it })
			new
		}

	/** Call with [lock] held. Changes nothing if it throws. */
	private fun replace(new: List<Breakpoint>) {
		val was = breakpoints.any { it.active }
		val now = new.any { it.active }
		if (now) installHook()
		if (now && !was) strandedListener?.prepare()
		breakpoints = new
		removeUnusedHook()
	}

	/** Call with [lock] held. */
	private fun installHook() {
		if (!hookInstalled) {
			hook.install(callback)
			messages?.keep(true)
		}
		hookInstalled = true
	}

	/**
	 * Call with [lock] held. Without a breakpoint the hook is still needed to fail the statements of an aborted
	 * transaction, to stop after one that runs, and to end [AppLocks.beginUndo].
	 */
	private fun removeUnusedHook() {
		if (!hookInstalled || aborted.isNotEmpty() || running.isNotEmpty() || breakpoints.any { it.active }) return
		if (started.values.any { it.undo }) return
		hook.install(null)
		messages?.keep(false)
		hookInstalled = false
		// Nobody is told any more that they end.
		started.clear()
		transactions.clear()
	}

	/** The list is read inside [saveLock], so that the last to write has the latest. */
	private fun save() {
		synchronized(saveLock) {
			saved =
				try {
					save(breakpoints)
					true
				} catch (e: Exception) {
					log("could not save the breakpoints", e)
					false
				}
		}
	}

	fun list(): List<Breakpoint> = breakpoints

	/** The statements waiting now, oldest first. */
	fun paused(): List<PausedStatement> = synchronized(lock) { pauses.values.map { it.statement } }

	/**
	 * Returns false if no such statement is paused. With [record] it is also kept in the record. With [stopAfter] it
	 * pauses again when it has run, with the same id and its [PausedStatement.outcome], before the app gets that; no
	 * effect on one that has. With [undo] what it changed is taken back, though the app gets its outcome; no effect on one
	 * without [PausedStatement.canUndo].
	 */
	fun resume(
		id: Long,
		record: Boolean = false,
		stopAfter: Boolean = false,
		undo: Boolean = false,
	): Boolean =
		release(id) {
			it.undoes = undo
			val runs = it.statement.array?.skips != true
			if (record && runs) record(it.statement.copy(undone = undo && it.statement.canUndo))
			if (stopAfter && runs && it.statement.outcome == null) {
				// Here and not on the app's thread, or a resumeAll before that wakes up would miss it.
				running = running + (it.sqlite3 to Run(it.statement, it.autoResumeMs))
				// Its breakpoint can have been removed meanwhile, and the hook with it.
				installHook()
			}
		}

	/**
	 * Has a paused statement run with other values when it is resumed: [edits], by index, null for NULL. They add to
	 * earlier ones, or with [reset] replace them all. The app's own objects do not change. Returns the statement as it
	 * would run, or null if no such statement is paused.
	 *
	 * @throws IndexOutOfBoundsException if the statement has no such value; then nothing changes.
	 * @throws IllegalStateException if the statement has already run.
	 */
	fun edit(
		id: Long,
		edits: Map<Int, Any?>,
		reset: Boolean = false,
	): PausedStatement? =
		synchronized(lock) {
			val pause = pauses[id] ?: return null
			check(pause.statement.outcome == null)
			edits.keys.find { it !in pause.appArgs.indices }?.let { throw IndexOutOfBoundsException("$it") }
			pause.edits = if (reset) edits.toMap() else pause.edits + edits
			val edited = pause.statement.withEdits(pause.appArgs, pause.edits)
			val array = if (reset) pause.appArray else edited.array
			edited.copy(array = array?.withArgs(edited.args)).also { pause.statement = it }
		}

	/**
	 * Has the app store [rows] in place of those of a paused statement's array that it has not stored yet
	 * ([StatementArray.remaining]). The statement runs with the values of the first; without any it does not run. That is unless
	 * the app has its item already ([StatementArray.hasGiven]): then it stays as it is. Returns the
	 * statement as [edit] does, or null if it is no longer paused with this [array], before or after it [ran].
	 *
	 * @throws IllegalStateException if the array cannot be edited; then nothing changes.
	 */
	fun editArray(
		id: Long,
		array: StatementArray,
		ran: Boolean,
		rows: List<StatementArray.Row>,
	): PausedStatement? =
		synchronized(lock) {
			val pause = pauses[id] ?: return null
			val statement = pause.statement
			// It can have run meanwhile and paused again, and then rows would store its item once more.
			if (statement.array !== array || ran != (statement.outcome != null)) return null
			check(statement.arrayEditable && array.refusal(ran, rows) == null)
			val values = if (array.hasGiven(ran)) null else rows.firstOrNull()?.values
			if (values != null) {
				pause.edits =
					values.indices
						.filterNot { StatementArray.same(values[it], pause.appArgs[it]) }
						.associateWith { values[it] }
			}
			statement
				.withEdits(pause.appArgs, pause.edits)
				.copy(array = array.withRemaining(ran, rows))
				.also { pause.statement = it }
		}

	/** Puts an array's edits back: for a statement that has run, which [edit] refuses. Returns null if it is not paused. */
	fun resetArray(id: Long): PausedStatement? =
		synchronized(lock) {
			val pause = pauses[id] ?: return null
			if (pause.statement.outcome == null) return edit(id, emptyMap(), reset = true)
			pause.statement.copy(array = pause.appArray).also { pause.statement = it }
		}

	/**
	 * Ends the pause with an exception in the app; the statement does not run, or if it has, the app gets this in place of
	 * its outcome, and what it changed stays unless [undo] and [PausedStatement.canUndo]. [failure] is called on the app's
	 * thread, so that the exception has its stack trace. Returns false if no such statement is paused.
	 */
	fun fail(
		id: Long,
		undo: Boolean = true,
		failure: () -> RuntimeException,
	): Boolean =
		release(id) {
			it.undoes = undo
			it.failure = failure
		}

	/**
	 * Ends the pause of a statement inside a transaction and rolls that back, which frees its locks. The statement does not
	 * run, and it and each later one of the transaction fail, or an app that carries on would save them without the rest.
	 * That ends when the app ends the transaction, where a commit fails too. Returns false if no such statement is paused.
	 */
	fun abortTransaction(id: Long): Boolean = release(id) { it.aborts = true }

	/**
	 * Runs [sql] on the connection of a paused statement, on its thread, as [TransactionSql.run] does, and returns when that
	 * has ended. If the statement is resumed meanwhile it goes on after that. Returns null if no such statement is paused.
	 *
	 * @param onCancel registers an action that cancels the call, until the result is closed. A write that has started goes on.
	 * @throws DebugEngineException as [TransactionSql.run] does, or if the connection is busy.
	 * @throws TransactionLostException if the transaction is gone: the statement then fails as with [abortTransaction].
	 */
	fun runSql(
		id: Long,
		sql: String,
		args: List<Any?>,
		argNames: List<String>?,
		offset: Long,
		limits: QueryLimits,
		deadlineMillis: Long,
		writes: Boolean,
		onCancel: (() -> Unit) -> AutoCloseable = { AutoCloseable {} },
	): TransactionResult? {
		val (pause, task) =
			synchronized(lock) {
				val pause = pauses[id] ?: return null
				val task =
					SqlTask {
						guest(pause) {
							transactionSql.run(pause.sqlite3, sql, args, argNames, offset, limits, deadlineMillis, writes)
						}
					}
				pause.work += task
				pause to task
			}
		return onCancel { if (!task.cancel() && !writes) interrupt(task, pause.sqlite3) }.use {
			try {
				task.result.get((deadlineMillis - System.currentTimeMillis()).coerceAtLeast(0) + OVERTIME_MS, TimeUnit.MILLISECONDS)
			} catch (e: ExecutionException) {
				throw e.cause ?: e
			} catch (e: CancellationException) {
				if (synchronized(lock) { id !in pauses }) return null
				throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the call was cancelled before sql started")
			} catch (e: TimeoutException) {
				val started = !task.cancel()
				throw DebugEngineException(
					DebugEngineException.SQLITE_INTERRUPT,
					if (started) "sql is still running after its time limit" else "the time limit passed before sql started",
				)
			}
		}
	}

	/** SQLite can be reached only a moment after the task starts. */
	private fun interrupt(
		task: SqlTask,
		sqlite3: Long,
	) {
		while (!task.result.isDone && !transactionSql.interrupt(sqlite3)) Thread.sleep(1)
	}

	/** Runs [block], the user's SQL, on the paused thread. */
	private fun guest(
		pause: Pause,
		block: () -> TransactionResult,
	): TransactionResult {
		if (pause.aborts || pause.lost) throw TransactionLostException(null)
		// Its savepoint could not be undone then.
		if (isRunning(pause.sqlite3)) {
			throw DebugEngineException(DebugEngineException.SQLITE_MISUSE, "another statement is running on this connection")
		}
		debuggerWorks.set(true)
		val result =
			try {
				runCatching(block)
			} finally {
				debuggerWorks.set(false)
			}
		val now = transactionOf(pause.sqlite3)
		val before = pause.statement.transaction
		val lost = (before.open && !now.open) || (before.writes && !now.writes)
		synchronized(lock) {
			pause.statement = pause.statement.copy(transaction = now, canUndo = pause.statement.canUndo && !lost)
			// Outside a transaction only the statement itself is lost, which was not saved yet so that it could be undone.
			if (lost && before.open) pause.aborts = true
			if (lost && !before.open) pause.lost = true
		}
		if (lost) throw TransactionLostException(result.exceptionOrNull())
		return result.getOrThrow()
	}

	private fun release(
		id: Long,
		prepare: (Pause) -> Unit,
	): Boolean =
		synchronized(lock) {
			val pause = pauses.remove(id) ?: return false
			prepare(pause)
			pause.work += RESUME
			updateStranded()
			true
		}

	/** Returns how many statements were paused. One that runs now no longer stops when it ends, unless a breakpoint does it. */
	fun resumeAll(record: Boolean = false): Int =
		synchronized(lock) {
			val count = pauses.size
			if (record) pauses.values.forEach { if (it.statement.array?.skips != true) record(it.statement) }
			pauses.values.forEach { it.work += RESUME }
			pauses.clear()
			running = emptyMap()
			removeUnusedHook()
			updateStranded()
			count
		}

	/** Call with [lock] held. */
	private fun record(statement: PausedStatement) {
		if (recorded.size == MAX_RECORDED) {
			recorded.removeFirst()
			recordedDropped++
		}
		recorded += statement.recorded()
	}

	class Record(
		/** The latest [MAX_RECORDED], oldest first. */
		val statements: List<PausedStatement>,
		/** How many older ones were dropped. */
		val dropped: Long,
	)

	/** The statements recorded instead of paused, or as they were resumed. [clear] empties the record. */
	fun recorded(clear: Boolean = false): Record =
		synchronized(lock) {
			Record(recorded.toList(), recordedDropped).also {
				if (clear) {
					recorded.clear()
					recordedDropped = 0
				}
			}
		}

	/** Code on the Go's process ended ([lost]), or it is back. Never called: it is taken to be there. */
	fun setClientLost(lost: Boolean) {
		synchronized(lock) {
			clientLost = lost
			updateStranded()
		}
		clientKnown.countDown()
	}

	/** A client other than Code on the Go's process, or before it has said so, used the breakpoints: it can resume a statement. */
	fun clientSeen() = clientKnown.countDown()

	private fun awaitsClient() = clientDeadline != null && clientKnown.count > 0

	/** False if nobody has been heard from in time, so that nobody could resume a statement. */
	private fun hasClient(): Boolean {
		val deadline = clientDeadline ?: return true
		if (uninterruptibly { clientKnown.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) }) return true
		synchronized(lock) {
			if (!clientMissed) log("no client yet, so statements that match a saved breakpoint run; logged once", null)
			clientMissed = true
		}
		return false
	}

	/** Call with [lock] held, after any change of [pauses] or [clientLost]. */
	private fun updateStranded() {
		val now = clientLost && pauses.values.any { it.autoResumeMs == null }
		if (now == stranded) return
		stranded = now
		strandedListener?.onStranded(now)
	}

	private val callback =
		object : StatementCallback {
			override fun before(
				database: String,
				sql: String,
				args: Array<Any?>?,
				sqlite3: Long,
			) = beforeStatement(database, sql, args, sqlite3)

			override fun after(
				sqlite3: Long,
				outcome: StatementOutcome,
			) = afterStatement(sqlite3, outcome)

			override fun notCompiled(
				database: String,
				sql: String,
				sqlite3: Long,
				error: String,
			) = statementNotCompiled(database, sql, sqlite3, error)
		}

	private fun beforeStatement(
		database: String,
		sql: String,
		args: Array<Any?>?,
		sqlite3: Long,
	): Array<Any?>? {
		if (debuggerWorks.get() == true) return args
		// SQLite has compiled it by now.
		val said = messages?.take().orEmpty()
		val outer = started[sqlite3]?.takeIf { isRunning(sqlite3) }
		if (outer == null) {
			// The one before it ended in an Error, which the hook is not told of.
			started.remove(sqlite3)?.let { keepQuietly(it, sqlite3) }
			if (sqlite3 in running) synchronized(lock) { forgetRun(sqlite3) }
		}
		val abortedThread = aborted[sqlite3]
		if (abortedThread != null && isAborted(sqlite3, sql, abortedThread)) {
			if (sql == ROLLBACK || sql == COMMIT) forgetAborted(sqlite3)
			if (sql == ROLLBACK) return args
			throw abortError()
		}
		// One about the timeout itself must see the app's own.
		guarded { locks.waitOutPauses(sqlite3, on = !sql.contains("busy_timeout", ignoreCase = true)) }
		val facts = Facts(database, sql, args?.asList().orEmpty(), sqlite3)
		val now = breakpoints
		val atCommit = matchAtCommit(now, database, facts)
		val first = now.firstNotNullOfOrNull { if (it.stopsBefore) match(it, database, sql, facts) else null } ?: atCommit
		val later = now.mapNotNull { if (it.stopsAfterwards) match(it, database, sql, facts) else null }
		val pause = first?.let { pauseBefore(it, statement(database, sql, args, said), sqlite3) }
		// Nothing changes an edit once the pause is over.
		val edits = pause?.edits.orEmpty()
		val ranWith = if (args == null || edits.isEmpty()) args else Array(args.size) { i -> if (i in edits) edits[i] else args[i] }
		// Last, so that nothing can throw between AppLocks.beginUndo and the statement.
		if (outer != null) {
			outer.nested++
		} else if (later.isNotEmpty() || sqlite3 in running) {
			start(pause?.statement ?: statement(database, sql, args, said), later, sqlite3)
		}
		return ranWith
	}

	/**
	 * Remembers the [Breakpoint.atCommit] breakpoints that [sql] meets until its transaction ends, and returns one at the COMMIT.
	 * Also keeps [AppLocks.trackChanges] up to date.
	 */
	private fun matchAtCommit(
		now: List<Breakpoint>,
		database: String,
		facts: Facts,
	): Match? {
		val sql = facts.sql
		val sqlite3 = facts.sqlite3
		val begins = sql.startsWith("BEGIN")
		// Not for other breakpoints: it takes the place of a hook of the app's.
		if (begins && now.any { it.atCommit && it.active }) {
			if (guarded { locks.trackChanges(sqlite3, true) }) transactions[sqlite3] = Transaction()
			return null
		}
		val known = transactions[sqlite3]
		if (known === NO_TRANSACTION) return null
		if (known == null || begins || !transactionOf(sqlite3).open) {
			guarded { locks.trackChanges(sqlite3, false) }
			transactions[sqlite3] = NO_TRANSACTION
			return null
		}
		if (sql == COMMIT) return known.matches.firstOrNull(::isOn)
		if (sql == ROLLBACK) return null
		for (b in now) {
			if (!b.atCommit || known.matches.any { it.breakpoint.id == b.id }) continue
			match(b, database, sql, facts)?.let { known.matches += it }
		}
		return null
	}

	/** One that has not paused, so without an id. */
	private fun statement(
		database: String,
		sql: String,
		args: Array<Any?>?,
		said: List<String>,
	) = PausedStatement(
		id = 0,
		breakpointId = 0,
		access = null,
		database = database,
		sql = sql,
		args = args?.toList().orEmpty(),
		threadName = Thread.currentThread().name,
		onMainThread = onMainThread(),
		pausedAtMs = 0,
		messages = said,
	)

	/** Returns the pause once it is over, or null if there was none. */
	private fun pauseBefore(
		match: Match,
		statement: PausedStatement,
		sqlite3: Long,
	): Pause? {
		val sql = statement.sql
		val transaction = transactionOf(sqlite3)
		val records = match.breakpoint.recordIfWriteLocked && transaction.writes
		if (!records && !hasClient()) return null
		if (!mayStop(match, records)) return null
		// Now and not when it is asked for: only this thread can use the connection, and another one could find the database locked.
		val described =
			statement.copy(
				argColumns = columnsOf(sql, sqlite3, statement.argCount),
				explanation = if (records) null else explain(sql, sqlite3),
				array = if (records) null else arrayFor(sql),
				transaction = transaction,
			)
		return stop(described, match, records, sqlite3)?.also {
			waitFor(it)
			if (applyArray(it) && it.statement.array?.skips == true) throw RoomArrayPlan.Skipped()
		}
	}

	/** Returns whether the user edited the array and the app will store it so. */
	private fun applyArray(pause: Pause): Boolean {
		val array = pause.statement.array ?: return false
		if (!array.edited || array === pause.appArray) return false
		return try {
			array.apply(ran = pause.statement.outcome != null)
			true
		} catch (t: Throwable) {
			log("could not store an array as the user edited it", t)
			false
		}
	}

	/** By id: the breakpoint can have changed since, as when the user turns on a restored one. */
	private fun isOn(match: Match) = breakpoints.any { it.id == match.breakpoint.id && it.active }

	/** False if the breakpoint was removed or turned off since it was read, so that nobody expects a pause from it, or if nobody could end one. */
	private fun mayStop(
		match: Match,
		records: Boolean,
	) = synchronized(lock) { isOn(match) && (records || !clientLost || stranded) }

	/**
	 * Begins a pause at [match], to [waitFor], or records the statement if [records]. Returns null if there is no pause.
	 */
	private fun stop(
		statement: PausedStatement,
		match: Match,
		records: Boolean,
		sqlite3: Long,
	): Pause? =
		synchronized(lock) {
			// Again: describing it took time.
			if (!mayStop(match, records)) return null
			val stopped =
				statement.copy(
					id = if (statement.id == 0L) nextPauseId++ else statement.id,
					breakpointId = match.breakpoint.id,
					access = match.access,
					pausedAtMs = clock(),
				)
			if (records) {
				record(stopped)
				return null
			}
			begin(stopped, match.breakpoint.autoResumeMs, sqlite3)
		}

	private fun start(
		statement: PausedStatement,
		later: List<Match>,
		sqlite3: Long,
	) {
		val start = Started(statement, later, waitedOutMs(sqlite3), undo = wantsUndo(later, sqlite3))
		synchronized(lock) {
			if (!hookInstalled) return
			started[sqlite3] = start
		}
		if (!start.undo) return
		var began = false
		guarded { began = locks.beginUndo(sqlite3, statement.sql) }
		if (began) return
		synchronized(lock) {
			start.undo = false
			removeUnusedHook()
		}
	}

	/** Whether the statement about to run should be one the user can undo, if it stops when it ends. */
	private fun wantsUndo(
		later: List<Match>,
		sqlite3: Long,
	): Boolean {
		if (sqlite3 in running) return true
		// One that failed has undone itself.
		val stopping = later.map { it.breakpoint }.filterNot { it.onlyIfFailed }
		if (stopping.isEmpty()) return false
		if (transactionOf(sqlite3).open) return true
		// The statement would keep the write lock, also while it waits for a client, and the time to save it would not count.
		return !awaitsClient() && stopping.none { it.slowerThanMs != null || it.recordIfWriteLocked }
	}

	private fun afterStatement(
		sqlite3: Long,
		reported: StatementOutcome,
	) {
		if (debuggerWorks.get() == true) return
		val said = messages?.take().orEmpty()
		val start = started[sqlite3] ?: return
		if (start.nested > 0) {
			start.nested--
			return
		}
		started.remove(sqlite3)
		if (start.undo) synchronized(lock) { removeUnusedHook() }
		val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start.ns)
		// A wait that the user's own pause of another statement caused says nothing about this one.
		val ranMs = (tookMs - (waitedOutMs(sqlite3) - start.waitedOutMs).coerceAtLeast(0)).coerceAtLeast(0)
		val outcome = if (reported.error == null) reported.copy(changedRows = changedRowsOf(start.statement.sql, sqlite3)) else reported
		// SQLite has undone it by itself.
		if (outcome.error != null) keepQuietly(start, sqlite3)
		var pause: Pause? = null
		try {
			pause = stopIfWanted(start, outcome, ranMs, said, sqlite3)
			pause?.let(::waitFor)
			pause?.let(::applyArray)
		} finally {
			// Aborting the transaction has ended it too.
			if (start.undo && pause?.aborts != true) {
				try {
					endUndo(sqlite3, pause?.undoes == true)
				} finally {
					// Not the next statement's
					messages?.take()
				}
			}
		}
	}

	/** Returns the pause to wait for, or null if the statement does not stop. */
	private fun stopIfWanted(
		start: Started,
		outcome: StatementOutcome,
		ranMs: Long,
		said: List<String>,
		sqlite3: Long,
	): Pause? {
		val run = running[sqlite3]
		val match = if (run == null) start.later.firstOrNull { it.breakpoint.accepts(outcome, ranMs) && isOn(it) } else null
		if (run == null && match == null) return null
		val statement = run?.statement ?: start.statement
		val ended =
			statement.copy(
				// The provider has it by now as the user edited it before the statement ran.
				array = if (statement.array?.origin?.columns != null) arrayFor(statement.sql) else statement.array,
				transaction = transactionOf(sqlite3),
				outcome = outcome,
				ranMs = ranMs,
				canUndo = start.undo,
				messages = (statement.messages + said).distinct().takeLast(MAX_MESSAGES),
			)
		return if (match != null) stopAfterwards(ended, match, sqlite3) else stopAsAsked(ended, run!!, sqlite3)
	}

	/** Throws what the app gets if SQLite cannot save the statement, as when it saves it by itself. */
	private fun endUndo(
		sqlite3: Long,
		undo: Boolean,
	) = try {
		locks.endUndo(sqlite3, undo)
	} catch (e: DebugEngineException) {
		throw StatementError.exception(e.sqliteCode, e.message.orEmpty())
	}

	/** For a statement that failed, or whose end was not reported. */
	private fun keepQuietly(
		start: Started,
		sqlite3: Long,
	) {
		if (start.undo) guarded { locks.endUndo(sqlite3, false) }
		start.undo = false
	}

	/** Breakpoints that stop a statement before it runs do not see it: it never does. Nor do those on a table, as SQLite names none. */
	private fun statementNotCompiled(
		database: String,
		sql: String,
		sqlite3: Long,
		error: String,
	) {
		if (debuggerWorks.get() == true) return
		val said = messages?.take().orEmpty()
		val outcome = StatementOutcome(null, 0, error)
		val match =
			breakpoints.firstNotNullOfOrNull { b ->
				if (b.stopsAfterwards && b.accepts(outcome, 0)) match(b, database, sql, null) else null
			} ?: return
		val ended = statement(database, sql, null, said).copy(transaction = transactionOf(sqlite3), outcome = outcome)
		stopAfterwards(ended, match, sqlite3)?.let(::waitFor)
	}

	private fun stopAfterwards(
		ended: PausedStatement,
		match: Match,
		sqlite3: Long,
	): Pause? {
		val records = match.breakpoint.recordIfWriteLocked && ended.transaction.writes
		if (!records && !hasClient()) return null
		if (!mayStop(match, records)) return null
		// Only now, so that a statement that does not stop costs nothing. One that paused before it ran has them already.
		val described =
			if (ended.id != 0L) {
				ended
			} else {
				ended.copy(
					argColumns = columnsOf(ended.sql, sqlite3, ended.argCount),
					explanation = if (records) null else explain(ended.sql, sqlite3),
					array = if (records) null else arrayFor(ended.sql),
				)
			}
		return stop(described, match, records, sqlite3)
	}

	/** The stop that [resume] was asked for. */
	private fun stopAsAsked(
		ended: PausedStatement,
		run: Run,
		sqlite3: Long,
	): Pause? =
		synchronized(lock) {
			// Taken out by resumeAll since
			if (sqlite3 !in running) return null
			forgetRun(sqlite3)
			if (clientLost && !stranded) return null
			begin(ended.copy(pausedAtMs = clock()), run.autoResumeMs, sqlite3)
		}

	/** Call with [lock] held. */
	private fun forgetRun(sqlite3: Long) {
		running = running - sqlite3
		removeUnusedHook()
	}

	/** Call with [lock] held, then [waitFor] without. */
	private fun begin(
		statement: PausedStatement,
		autoResumeMs: Long?,
		sqlite3: Long,
	) = Pause(statement, autoResumeMs, sqlite3).also {
		pauses[statement.id] = it
		updateStranded()
	}

	/** Returns when the statement may go on; throws if the user made it fail or aborted its transaction. */
	private fun waitFor(pause: Pause) {
		val sqlite3 = pause.sqlite3
		val sql = pause.statement.sql
		var holdsUp = pause.statement.transaction.locks && guarded { locks.pauseWithLocks(true) }
		val deadline = pause.autoResumeMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
		while (true) {
			val work =
				uninterruptibly {
					if (deadline ==
						null
					) {
						pause.work.take()
					} else {
						pause.work.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
					}
				}
			if (work == null || work === RESUME) break
			work.run()
			// The user's SQL can have taken the first lock.
			if (!holdsUp && pause.statement.transaction.locks) holdsUp = guarded { locks.pauseWithLocks(true) }
		}
		synchronized(lock) {
			pauses.remove(pause.statement.id)
			pause.work.forEach { (it as? SqlTask)?.cancel() }
			updateStranded()
			// Each of these ends the transaction when it is refused, or fails after it ran. A BEGIN that has not run does not:
			// the transaction is then one that a raw SAVEPOINT began.
			val ends = sql == ROLLBACK || sql == COMMIT || (sql.startsWith("BEGIN") && pause.statement.outcome != null)
			if (pause.aborts && !ends) {
				aborted = aborted + (sqlite3 to Thread.currentThread().id)
				// Its breakpoint can have been removed meanwhile, and the hook with it.
				installHook()
			}
		}
		if (pause.aborts) guarded { locks.abortTransaction(sqlite3) }
		if (holdsUp) guarded { locks.pauseWithLocks(false) }
		if (pause.aborts && sql != ROLLBACK) throw abortError()
		pause.failure?.let { throw it() }
		if (pause.lost) throw abortError()
	}

	/** False if the transaction is over, or [sqlite3] is a new connection at the old one's address. */
	private fun isAborted(
		sqlite3: Long,
		sql: String,
		thread: Long,
	): Boolean {
		if (transactionOf(sqlite3).open) {
			// requery keeps a connection for the thread whose transaction it is, and begins none inside another. So the aborted
			// one came from a raw SAVEPOINT, which the app can no longer release.
			if (!sql.startsWith("BEGIN") && thread == Thread.currentThread().id) return true
			guarded { locks.endAbortedTransaction(sqlite3) }
		}
		forgetAborted(sqlite3)
		return false
	}

	private fun forgetAborted(sqlite3: Long) =
		synchronized(lock) {
			aborted = aborted - sqlite3
			removeUnusedHook()
		}

	private fun abortError() = StatementError.ABORT.exception(ABORT_MESSAGE)

	private fun transactionOf(sqlite3: Long): TransactionState {
		var state = TransactionState()
		guarded { state = locks.transaction(sqlite3) }
		return state
	}

	private fun isRunning(sqlite3: Long): Boolean {
		var runs = false
		guarded { runs = locks.running(sqlite3) }
		return runs
	}

	private fun waitedOutMs(sqlite3: Long): Long {
		var ms = 0L
		guarded { ms = locks.waitedOutMs(sqlite3) }
		return ms
	}

	/** Returns whether [block] worked. What it throws must not reach the app. */
	private fun guarded(block: () -> Unit): Boolean =
		try {
			block()
			true
		} catch (t: Throwable) {
			if (!locksFailed) log("could not handle a database's locks; logged once", t)
			locksFailed = true
			false
		}

	private fun match(
		breakpoint: Breakpoint,
		database: String,
		sql: String,
		/** Null if SQLite could not compile the statement: then it meets no condition on tables or values. */
		facts: Facts?,
	): Match? {
		if (!breakpoint.active) return null
		if (!breakpoint.includeLibraryDatabases && File(database).name in LIBRARY_DATABASES) return null
		return try {
			if (breakpoint.sqlPattern?.containsMatchIn(sql) == false) return null
			val table = breakpoint.table
			val access =
				if (table == null) {
					null
				} else {
					val accepted = facts?.accesses.orEmpty().filter(table::accepts)
					// An UPDATE that also reads the table is shown as the update.
					accepted.firstOrNull { it.verb != TableVerb.READ } ?: accepted.firstOrNull() ?: return null
				}
			// Last, as it costs the most.
			if (breakpoint.expression != null || breakpoint.javaScript != null) {
				if (facts == null || !isTrue(breakpoint, facts)) return null
			}
			// Without a column condition it is only the first of several.
			Match(breakpoint, if (table?.column == null) access?.copy(column = null) else access)
		} catch (t: Throwable) {
			// Throwable: a pattern that backtracks too deep ends in a StackOverflowError, which must not reach the app.
			log("breakpoint ${breakpoint.id}'s pattern failed on a statement, which it did not pause", t)
			null
		}
	}

	/** For the values the app binds, not those the user changed. */
	private fun isTrue(
		breakpoint: Breakpoint,
		facts: Facts,
	): Boolean {
		val typeOf = { c: ParameterColumn -> c.table?.let { expressions.columnType(facts.sqlite3, it, c.column) } }
		// The app's functions can run statements.
		debuggerWorks.set(true)
		return try {
			(breakpoint.expression == null || isTrue(breakpoint, breakpoint.expression, facts, typeOf)) &&
				(breakpoint.javaScript == null || isTrue(breakpoint, breakpoint.javaScript, facts, typeOf))
		} catch (t: Throwable) {
			if (t is ConditionStoppedException) return false
			val message = t.message ?: t.toString()
			val known = expressionErrors.put(breakpoint.id, message)
			if (known == null) log("breakpoint ${breakpoint.id}'s condition failed on a statement, which it did not pause; logged once", t)
			false
		} finally {
			debuggerWorks.set(false)
		}
	}

	private fun isActive(id: Long) = breakpoints.any { it.id == id && it.active }

	/**
	 * After a condition took too long: or each statement of the app's would take as long, also after a restart. Not restored: checking its
	 * names must not turn it on.
	 */
	private fun turnOff(
		id: Long,
		message: String,
	) {
		change(id) { it.copy(enabled = false, offReason = "Its condition was stopped: $message.", restored = false) }
		// Not on the app's thread, which its StrictMode can forbid to write.
		Thread(::save, "sqlite-debugger-save").start()
	}

	private fun isTrue(
		breakpoint: Breakpoint,
		expression: StatementExpression,
		facts: Facts,
		typeOf: (ParameterColumn) -> String?,
	): Boolean {
		if (expression.columns.isNotEmpty()) requireColumns(facts, "?1")
		val values = expression.bind(facts.args, facts::columns, typeOf)
		if (values == null) return false
		val interrupt = expressions.interrupter(facts.sqlite3)
		return conditionRuns.run(breakpoint.id, breakpoint.conditionLimitMs, onMainThread(), { isActive(breakpoint.id) }, { interrupt() }) {
			expressions.evaluate(facts.sqlite3, expression.sql, values)
		}
	}

	private fun isTrue(
		breakpoint: Breakpoint,
		condition: JavaScriptCondition,
		facts: Facts,
		typeOf: (ParameterColumn) -> String?,
	): Boolean {
		if (condition.usesColumns) requireColumns(facts, "args[0]")
		val values = if (condition.usesColumns) condition.values(facts.args, facts.columns, typeOf) else emptyMap()
		val args = condition.args(facts.args)
		val limitMs = breakpoint.conditionLimitMs
		val wanted = { isActive(breakpoint.id) }
		val host = scriptHost(breakpoint, facts)
		val interruptSql = expressions.interrupter(facts.sqlite3)
		val interrupt = { run: Long ->
			javaScript.stop(run)
			interruptSql()
		}
		return javaScript.exclusively(limitMs, wanted) {
			conditionRuns.run(breakpoint.id, limitMs, onMainThread(), wanted, interrupt) { run ->
				javaScript.evaluate(condition.text, args, values, host, limitMs, run)
			}
		}
	}

	private fun scriptHost(
		breakpoint: Breakpoint,
		facts: Facts,
	) = JavaScriptHost { name, args ->
		when (name) {
			"statement" -> statementFact(args[0] as String, facts)
			"stack" -> callersOf(Throwable().stackTrace)
			"query" -> queryForScript(facts.sqlite3, args)
			"log" -> logForScript(breakpoint.id, args[0].toString())
			else -> (scriptIo.function(name) ?: throw IllegalArgumentException("no function $name"))(args)
		}
	}

	private fun statementFact(
		name: String,
		facts: Facts,
	): Any? =
		when (name) {
			"sql" -> facts.sql
			"database" -> facts.database
			"thread" -> Thread.currentThread().name
			"mainThread" -> onMainThread()
			"tables" -> Array(facts.accesses.size) { i -> facts.accesses[i].let { arrayOf(it.verb.name, it.table, it.column) } }
			else -> transactionOf(facts.sqlite3).let { arrayOf(it.open, it.writes) }
		}

	private fun queryForScript(
		sqlite3: Long,
		args: Array<Any?>,
	): Any {
		val sql = args.getOrNull(0) as? String ?: throw IllegalArgumentException("db.query needs a text of SQL")
		// SQLite would not tell which of them an interrupt is for.
		check(!isRunning(sqlite3)) { "another statement is running on this connection" }
		val values = args.drop(1).map { if (it is Boolean) (if (it) 1L else 0L) else it }
		// ConditionRuns ends it at the condition's own limit.
		val deadline = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)
		val rows = transactionSql.run(sqlite3, sql, values, null, 0, SCRIPT_LIMITS, deadline, false).rows
		check(!rows.hasMore && rows.truncatedCells == 0) {
			"db.query gives at most ${SCRIPT_LIMITS.maxRows} rows and ${SCRIPT_LIMITS.maxTotalBytes shr 20} MB: add a LIMIT"
		}
		return arrayOf(rows.columns.toTypedArray<Any?>(), Array(rows.rows.size) { rows.rows[it].toTypedArray() })
	}

	private fun logForScript(
		id: Long,
		text: String,
	): Any? {
		val line = text.take(MAX_SCRIPT_LINE)
		val lines = scriptLogs.getOrPut(id) { ArrayDeque() }
		synchronized(lines) {
			if (lines.size == MAX_SCRIPT_LOG) lines.removeFirst()
			lines.addLast(line)
		}
		log("breakpoint $id: $line", null)
		return null
	}

	private fun requireColumns(
		facts: Facts,
		instead: String,
	) = check(facts.args.isEmpty() || facts.columns.isNotEmpty()) {
		"the columns of this statement's values are not known; use $instead and so on"
	}

	private fun tablesOf(
		sql: String,
		sqlite3: Long,
	): List<TableAccess> =
		try {
			tableAccess(sqlite3, sql)
		} catch (t: Throwable) {
			if (!tablesFailed) log("no breakpoint on a table can match a statement, as its tables are not known; logged once", t)
			tablesFailed = true
			emptyList()
		}

	private fun explain(
		sql: String,
		sqlite3: Long,
	): StatementExplanation =
		try {
			explainStatement(sqlite3, sql)
		} catch (t: Throwable) {
			StatementExplanation(null, emptyList(), t.message ?: t.toString())
		}

	private fun arrayFor(sql: String): StatementArray? {
		debuggerWorks.set(true)
		return try {
			statementArray(sql)
		} catch (t: Throwable) {
			if (!arrayFailed) log("could not read the array a statement is part of; logged once", t)
			arrayFailed = true
			null
		} finally {
			debuggerWorks.set(false)
		}
	}

	private fun columnsOf(
		sql: String,
		sqlite3: Long,
		args: Int,
	): List<ParameterColumn?> {
		if (args == 0) return emptyList()
		return try {
			parameterColumns(sqlite3, sql, minOf(args, MAX_NAMED_ARGS))
		} catch (t: Throwable) {
			if (!columnsFailed) log("could not tell which columns a statement's values go with; logged once", t)
			columnsFailed = true
			emptyList()
		}
	}

	private fun changedRowsOf(
		sql: String,
		sqlite3: Long,
	): Long? =
		try {
			changedRows(sqlite3, sql)
		} catch (t: Throwable) {
			if (!changesFailed) log("could not tell how many rows a statement changed; logged once", t)
			changesFailed = true
			null
		}

	/** An interrupt of the app's thread does not end the wait in [block]; the thread finds its flag set afterwards, as without one. */
	private fun <T> uninterruptibly(block: () -> T): T {
		var interrupted = false
		try {
			while (true) {
				try {
					return block()
				} catch (e: InterruptedException) {
					interrupted = true
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
	}

	companion object {
		/** How long after [restore] a match waits for a client. Less than the 10 s after which Android can kill an app that is starting. */
		const val CLIENT_WAIT_MS = 5_000L

		/** How many of [PausedStatement.messages] are kept, as in sqlitedbg_jni.c. */
		private const val MAX_MESSAGES = 8

		/** How many statements the record keeps. */
		const val MAX_RECORDED = 100

		/** How many lines of a breakpoint's [scriptLog] are kept, and how much of each. */
		const val MAX_SCRIPT_LOG = 50
		const val MAX_SCRIPT_LINE = 1000

		/** For a script's db.query: less than its engine may hold. */
		private val SCRIPT_LIMITS = QueryLimits(10_000, maxTextBytes = 4 shl 20, maxBlobBytes = 4 shl 20, maxTotalBytes = 8 shl 20)

		/** The most bound values of a statement whose columns are looked up. */
		const val MAX_NAMED_ARGS = 1000

		/** How long [runSql] waits after its time limit, which SQLite notices only now and then. */
		private const val OVERTIME_MS = 5_000L

		private val RESUME = Runnable {}
		private val NO_TRANSACTION = Transaction()

		private const val ABORT_MESSAGE = "the database debugger rolled this transaction back"

		/** requery's own, which it also runs in place of any statement of the app's that begins with such a word. */
		private const val ROLLBACK = "ROLLBACK;"
		private const val COMMIT = "COMMIT;"

		/** Databases a library creates, by file name, and the library. */
		val LIBRARY_DATABASES = mapOf("androidx.work.workdb" to "androidx.work")
	}
}
