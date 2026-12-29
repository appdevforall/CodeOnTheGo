package org.appdevforall.sqlitedebugger.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Calls back before each statement the app runs, on the app's thread, while a callback is installed. */
interface StatementHook {
	/**
	 * Replaces the callback; null stops the calls. What the callback throws goes to the app in place of running the statement.
	 *
	 * @throws BreakpointsUnavailableException if the app's SQLite cannot call back.
	 */
	fun install(callback: ((database: String, sql: String, args: Array<Any?>?, sqlite3: Long) -> Unit)?)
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
	/** The user's choice. */
	val enabled: Boolean = true,
	/** Why the debugger turned it off in this process, or null. Not saved: the next process tries again. */
	val offReason: String? = null,
	/** Saved by an earlier process, so its names have not been checked in this one. */
	val restored: Boolean = false,
) {
	val active get() = enabled && offReason == null
}

class PausedStatement(
	/** Unique within the process, never reused. */
	val id: Long,
	val breakpointId: Long,
	/** What met the breakpoint's table condition; null if it has none. Its column is null if the condition has none. */
	val access: TableAccess?,
	val database: String,
	val sql: String,
	val args: List<Any?>,
	val threadName: String,
	val onMainThread: Boolean,
	val pausedAtMs: Long,
)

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
 * has passed.
 *
 * The hook is installed only while a breakpoint is on, so an app without one pays nothing.
 *
 * While Code on the Go is gone ([setClientLost]), a statement that was already waiting leaves the app stranded, unless
 * it resumes by itself. If none was, matching statements run without a pause, since nobody could resume them. The same
 * goes for saved breakpoints ([restore]) until something is known to be there, for which the first match waits a little.
 */
class StatementBreakpoints(
	private val hook: StatementHook,
	/** The tables a statement uses, asked on the app's thread with its connection (a `sqlite3*`). */
	private val tableAccess: (sqlite3: Long, sql: String) -> List<TableAccess>,
	private val onMainThread: () -> Boolean = { false },
	private val clock: () -> Long = System::currentTimeMillis,
	private val log: (String, Throwable?) -> Unit = { _, _ -> },
	private val strandedListener: StrandedListener? = null,
	/** Stores the list for the next process. Called after each change, on the thread that made it. */
	private val save: (List<Breakpoint>) -> Unit = {},
	private val clientWaitMs: Long = CLIENT_WAIT_MS,
) {
	private class Pause(
		val statement: PausedStatement,
		val resumesByItself: Boolean,
	) {
		val resumed = CountDownLatch(1)

		/** Makes what the statement throws instead of running; null lets it run. */
		var failure: (() -> RuntimeException)? = null
	}

	/** Set at the first statement whose tables SQLite did not tell, or an app's every statement could be logged. */
	@Volatile private var tablesFailed = false

	/** Guards every change below. The app's threads read [breakpoints] without it. */
	private val lock = Any()

	@Volatile private var breakpoints: List<Breakpoint> = emptyList()
	private val pauses = LinkedHashMap<Long, Pause>()
	private var nextBreakpointId = 1L
	private var nextPauseId = 1L
	private var clientLost = false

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
	): Breakpoint =
		synchronized(lock) {
			val added = Breakpoint(nextBreakpointId, sqlPattern, table, autoResumeMs, includeLibraryDatabases)
			replace(breakpoints + added)
			nextBreakpointId++
			added
		}.also { save() }

	/** Statements it has paused stay paused. Returns false if there is no such breakpoint. */
	fun remove(id: Long): Boolean {
		synchronized(lock) {
			val left = breakpoints.filterNot { it.id == id }
			if (left.size == breakpoints.size) return false
			replace(left)
		}
		save()
		return true
	}

	/**
	 * Turns a breakpoint on or off, by the user's choice, which ends [Breakpoint.offReason] and [Breakpoint.restored].
	 * Statements it has paused stay paused. Returns null if there is no such breakpoint.
	 *
	 * @throws BreakpointsUnavailableException as [add] does.
	 */
	fun setEnabled(
		id: Long,
		enabled: Boolean,
	): Breakpoint? = change(id) { it.copy(enabled = enabled, offReason = null, restored = false) }?.also { save() }

	/** Turns a [Breakpoint.restored] breakpoint off for this process, or with null back on. Anything else is left alone. */
	fun setOffReason(
		id: Long,
		reason: String?,
	) {
		change(id) { if (it.restored) it.copy(offReason = reason) else it }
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
		if (now && !was) {
			hook.install(::beforeStatement)
			strandedListener?.prepare()
		}
		breakpoints = new
		if (was && !now) hook.install(null)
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

	/** Returns false if no such statement is paused. */
	fun resume(id: Long): Boolean = release(id, failure = null)

	/**
	 * Ends the pause with an exception in the app; the statement does not run. [failure] is called on the app's thread,
	 * so that the exception has its stack trace. Returns false if no such statement is paused.
	 */
	fun fail(
		id: Long,
		failure: () -> RuntimeException,
	): Boolean = release(id, failure)

	private fun release(
		id: Long,
		failure: (() -> RuntimeException)?,
	): Boolean =
		synchronized(lock) {
			val pause = pauses.remove(id) ?: return false
			pause.failure = failure
			pause.resumed.countDown()
			updateStranded()
			true
		}

	/** Returns how many statements were paused. */
	fun resumeAll(): Int =
		synchronized(lock) {
			val count = pauses.size
			pauses.values.forEach { it.resumed.countDown() }
			pauses.clear()
			updateStranded()
			count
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

	/** False if nobody has been heard from in time, so that nobody could resume a statement. */
	private fun hasClient(): Boolean {
		val deadline = clientDeadline ?: return true
		if (awaitUninterruptibly(clientKnown, deadline)) return true
		synchronized(lock) {
			if (!clientMissed) log("no client yet, so statements that match a saved breakpoint run; logged once", null)
			clientMissed = true
		}
		return false
	}

	/** Call with [lock] held, after any change of [pauses] or [clientLost]. */
	private fun updateStranded() {
		val now = clientLost && pauses.values.any { !it.resumesByItself }
		if (now == stranded) return
		stranded = now
		strandedListener?.onStranded(now)
	}

	private fun beforeStatement(
		database: String,
		sql: String,
		args: Array<Any?>?,
		sqlite3: Long,
	) {
		val (breakpoint, access) = firstMatch(database, sql, sqlite3) ?: return
		if (!hasClient()) return
		val main = onMainThread()
		val pause =
			synchronized(lock) {
				// Removed or turned off since it was read: nobody expects a pause from it any more.
				if (breakpoint !in breakpoints) return
				if (clientLost && !stranded) return
				val statement =
					PausedStatement(
						nextPauseId++,
						breakpoint.id,
						access,
						database,
						sql,
						args?.toList().orEmpty(),
						Thread.currentThread().name,
						main,
						clock(),
					)
				Pause(statement, resumesByItself = breakpoint.autoResumeMs != null).also {
					pauses[statement.id] = it
					updateStranded()
				}
			}
		awaitUninterruptibly(pause.resumed, breakpoint.autoResumeMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) })
		val failure =
			synchronized(lock) {
				pauses.remove(pause.statement.id)
				updateStranded()
				pause.failure
			}
		if (failure != null) throw failure()
	}

	/** With the access that met its table condition, if it has one. */
	private fun firstMatch(
		database: String,
		sql: String,
		sqlite3: Long,
	): Pair<Breakpoint, TableAccess?>? {
		// Asked for at most once a statement, and only if a breakpoint gets as far as its table condition.
		var accesses: List<TableAccess>? = null
		for (breakpoint in breakpoints) {
			if (!breakpoint.active) continue
			if (!breakpoint.includeLibraryDatabases && File(database).name in LIBRARY_DATABASES) continue
			try {
				if (breakpoint.sqlPattern?.containsMatchIn(sql) == false) continue
				val table = breakpoint.table ?: return breakpoint to null
				val used = accesses ?: tablesOf(sql, sqlite3).also { accesses = it }
				val access = used.firstOrNull(table::accepts) ?: continue
				// Without a column condition it is only the first of several.
				return breakpoint to if (table.column == null) access.copy(column = null) else access
			} catch (t: Throwable) {
				// Throwable: a pattern that backtracks too deep ends in a StackOverflowError, which must not reach the app.
				log("breakpoint ${breakpoint.id}'s pattern failed on a statement, which it did not pause", t)
			}
		}
		return null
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

	/**
	 * An interrupt of the app's thread does not end the wait; the thread finds its flag set afterwards, as without one.
	 * [deadline] is in System.nanoTime(). Returns whether [latch] opened by then.
	 */
	private fun awaitUninterruptibly(
		latch: CountDownLatch,
		deadline: Long?,
	): Boolean {
		var interrupted = false
		try {
			while (true) {
				try {
					if (deadline != null) return latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
					latch.await()
					return true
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

		/** Databases a library creates, by file name, and the library. */
		val LIBRARY_DATABASES = mapOf("androidx.work.workdb" to "androidx.work")
	}
}
