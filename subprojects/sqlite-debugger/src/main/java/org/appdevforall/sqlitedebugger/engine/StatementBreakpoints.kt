package org.appdevforall.sqlitedebugger.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Calls back before each statement the app runs, on the app's thread, while a callback is installed. */
interface StatementHook {
	/**
	 * Replaces the callback; null stops the calls.
	 *
	 * @throws BreakpointsUnavailableException if the app's SQLite cannot call back.
	 */
	fun install(callback: ((database: String, sql: String, args: Array<Any?>?) -> Unit)?)
}

class BreakpointsUnavailableException(
	message: String,
	cause: Throwable,
) : Exception(message, cause)

data class Breakpoint(
	/** Unique within the process, never reused. */
	val id: Long,
	/** Matched anywhere in the statement's text as the app wrote it, ignoring case. */
	val sqlPattern: Regex,
	/** Resume a statement by itself after this long; null waits until it is resumed. */
	val autoResumeMs: Long?,
	/** Also stop in databases a library owns ([StatementBreakpoints.LIBRARY_DATABASES]). */
	val includeLibraryDatabases: Boolean,
)

class PausedStatement(
	/** Unique within the process, never reused. */
	val id: Long,
	val breakpointId: Long,
	val database: String,
	val sql: String,
	val args: List<Any?>,
	val threadName: String,
	val onMainThread: Boolean,
	val pausedAtMs: Long,
)

/**
 * Breakpoints on the text of the app's statements (ADFA-7872). A statement that matches one waits, on the
 * app's own thread and before it starts, until it is resumed. The app sees only that time has passed.
 *
 * The hook is installed only while a breakpoint exists, so an app without one pays nothing.
 */
class StatementBreakpoints(
	private val hook: StatementHook,
	private val onMainThread: () -> Boolean = { false },
	private val clock: () -> Long = System::currentTimeMillis,
	private val log: (String, Throwable) -> Unit = { _, _ -> },
) {
	private class Pause(
		val statement: PausedStatement,
	) {
		val resumed = CountDownLatch(1)
	}

	/** Guards every change below. The app's threads read [breakpoints] without it. */
	private val lock = Any()

	@Volatile private var breakpoints: List<Breakpoint> = emptyList()
	private val pauses = LinkedHashMap<Long, Pause>()
	private var nextBreakpointId = 1L
	private var nextPauseId = 1L

	/** @throws BreakpointsUnavailableException if the app's SQLite has no hook for them. */
	fun add(
		sqlPattern: Regex,
		autoResumeMs: Long? = null,
		includeLibraryDatabases: Boolean = false,
	): Breakpoint =
		synchronized(lock) {
			if (breakpoints.isEmpty()) hook.install(::beforeStatement)
			Breakpoint(nextBreakpointId++, sqlPattern, autoResumeMs, includeLibraryDatabases).also { breakpoints = breakpoints + it }
		}

	/** Statements it has paused stay paused. Returns false if there is no such breakpoint. */
	fun remove(id: Long): Boolean =
		synchronized(lock) {
			val left = breakpoints.filterNot { it.id == id }
			if (left.size == breakpoints.size) return false
			breakpoints = left
			if (left.isEmpty()) hook.install(null)
			true
		}

	fun list(): List<Breakpoint> = breakpoints

	/** The statements waiting now, oldest first. */
	fun paused(): List<PausedStatement> = synchronized(lock) { pauses.values.map { it.statement } }

	/** Returns false if no such statement is paused. */
	fun resume(id: Long): Boolean =
		synchronized(lock) {
			val pause = pauses.remove(id) ?: return false
			pause.resumed.countDown()
			true
		}

	/** Returns how many statements were paused. */
	fun resumeAll(): Int =
		synchronized(lock) {
			val count = pauses.size
			pauses.values.forEach { it.resumed.countDown() }
			pauses.clear()
			count
		}

	private fun beforeStatement(
		database: String,
		sql: String,
		args: Array<Any?>?,
	) {
		val breakpoint = breakpoints.firstOrNull { matches(it, database, sql) } ?: return
		val main = onMainThread()
		val pause =
			synchronized(lock) {
				// Removed since it was read: nobody expects a pause from it any more.
				if (breakpoint !in breakpoints) return
				val statement =
					PausedStatement(
						nextPauseId++,
						breakpoint.id,
						database,
						sql,
						args?.toList().orEmpty(),
						Thread.currentThread().name,
						main,
						clock(),
					)
				Pause(statement).also { pauses[statement.id] = it }
			}
		await(pause, breakpoint.autoResumeMs)
		synchronized(lock) { pauses.remove(pause.statement.id) }
	}

	private fun matches(
		breakpoint: Breakpoint,
		database: String,
		sql: String,
	): Boolean {
		if (!breakpoint.includeLibraryDatabases && File(database).name in LIBRARY_DATABASES) return false
		return try {
			breakpoint.sqlPattern.containsMatchIn(sql)
		} catch (t: Throwable) {
			// Throwable: a pattern that backtracks too deep ends in a StackOverflowError, which must not reach the app.
			log("breakpoint ${breakpoint.id}'s pattern failed on a statement, which was not paused", t)
			false
		}
	}

	/** An interrupt of the app's thread does not end the pause; the thread finds its flag set afterwards, as without one. */
	private fun await(
		pause: Pause,
		autoResumeMs: Long?,
	) {
		val deadline = autoResumeMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
		var interrupted = false
		while (true) {
			try {
				if (deadline == null) pause.resumed.await() else pause.resumed.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
				break
			} catch (e: InterruptedException) {
				interrupted = true
			}
		}
		if (interrupted) Thread.currentThread().interrupt()
	}

	companion object {
		/** Databases a library creates, by file name, and the library. */
		val LIBRARY_DATABASES = mapOf("androidx.work.workdb" to "androidx.work")
	}
}
