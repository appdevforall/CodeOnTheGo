package org.appdevforall.sqlitedebugger.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A breakpoint's condition did not end in time. */
class ConditionTooSlowException(
	limitMs: Int,
) : Exception("it did not end within $limitMs ms")

/** The user turned a breakpoint off while its condition ran. */
internal class ConditionStoppedException : Exception("the breakpoint was turned off")

/** What the user should know of a breakpoint's condition that took too long. */
data class ConditionNotice(
	val breakpointId: Long,
	/** 0 if the user turned the breakpoint off instead. */
	val limitMs: Int,
	val threadName: String,
	/** True if it still runs, though the debugger tried to end it; false once the statement goes on. */
	val stuck: Boolean,
	/** Where the app's code is, as `Names.normalize(Names.kt:42)`, if [stuck] and that is known. */
	val at: String? = null,
)

/** A condition that runs now. */
class RunningCondition(
	val ms: Long,
	val threadName: String,
	val onMainThread: Boolean,
	/** As [ConditionNotice.at]. */
	val at: String?,
)

/**
 * Runs the conditions of breakpoints, and ends one that takes too long or whose breakpoint the user turned off (ADFA-7872).
 *
 * A function of the app's ends by itself, at its next turn of a loop or call ([LoopChecks]), or when it is woken from a wait. What
 * cannot be ended, such as a loop in C or a wait for a lock, still runs when the caller is told that it is stuck.
 */
internal class ConditionRuns(
	/** A condition has taken too long and may never end. Called once, on another thread. */
	private val late: (breakpointId: Long, message: String) -> Unit,
	/** It did not end soon after that or after [stop]; then told again once it has, on its own thread. */
	private val notice: (ConditionNotice) -> Unit,
	private val stuckAfterMs: Long = 500,
) {
	private enum class Why { LATE, STOPPED }

	private class Run(
		val id: Long,
		val breakpointId: Long,
		val limitMs: Int,
		val onMainThread: Boolean,
		val interrupt: (Long) -> Unit,
	) {
		val thread: Thread = Thread.currentThread()
		val startedNs = System.nanoTime()

		// What follows is guarded by this.
		var over = false
		var why: Why? = null
		var stoppedNs = 0L
		var told = false
		var woken = false
	}

	private val runs = ConcurrentHashMap<Long, Run>()
	private val ids = AtomicLong()
	private val timer =
		ScheduledThreadPoolExecutor(1) { task -> Thread(task, "sqlite-debugger-limit").apply { isDaemon = true } }
			.apply { removeOnCancelPolicy = true }

	/**
	 * What [work] returns or throws. Both get an id of this run.
	 *
	 * @param limitMs 0 for none.
	 * @param interrupt called on another thread to end it, perhaps several times, and never after this returns.
	 * @throws ConditionTooSlowException if it took too long, however it ended.
	 * @throws ConditionStoppedException after [stop].
	 */
	fun run(
		breakpointId: Long,
		limitMs: Int,
		onMainThread: Boolean,
		interrupt: (Long) -> Unit,
		work: (Long) -> Boolean,
	): Boolean {
		val run = Run(ids.incrementAndGet(), breakpointId, limitMs, onMainThread, interrupt)
		val wasInterrupted = run.thread.isInterrupted
		runs[run.id] = run
		val timeout = if (limitMs > 0) timer.schedule({ end(run, Why.LATE) }, limitMs.toLong(), TimeUnit.MILLISECONDS) else null
		val result = runCatching { work(run.id) }
		val why =
			synchronized(run) {
				run.over = true
				run.why
			}
		timeout?.cancel(false)
		runs.remove(run.id)
		if (why == Why.STOPPED && run.told) notice(ConditionNotice(breakpointId, 0, run.thread.name, false))
		if (why != null) {
			LoopChecks.clear(run.thread)
			// The app's next wait would end at once.
			if (run.woken) {
				Thread.interrupted()
				if (wasInterrupted) run.thread.interrupt()
			}
		}
		when (why) {
			Why.LATE -> throw ConditionTooSlowException(limitMs)
			Why.STOPPED -> throw ConditionStoppedException()
			null -> return result.getOrThrow()
		}
	}

	/** Ends what runs for a breakpoint. */
	fun stop(breakpointId: Long) {
		for (run in runs.values) {
			if (run.breakpointId == breakpointId) timer.execute { end(run, Why.STOPPED) }
		}
	}

	/** The one of a breakpoint's that has run longest, or null. */
	fun running(breakpointId: Long): RunningCondition? {
		val run = runs.values.filter { it.breakpointId == breakpointId }.minByOrNull { it.startedNs } ?: return null
		val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - run.startedNs)
		return RunningCondition(ms, run.thread.name, run.onMainThread, placeOf(run.thread.stackTrace))
	}

	/** Tries to end [run], again and again: a function can wait or catch the error more than once. On [timer]'s thread. */
	private fun end(
		run: Run,
		reason: Why,
	) {
		var first = false
		var tell = false
		synchronized(run) {
			if (run.over) return
			val now = System.nanoTime()
			if (run.why == null) {
				first = true
				run.why = reason
				run.stoppedNs = now
				LoopChecks.stop(run.thread)
			} else if (!run.told && now - run.stoppedNs >= TimeUnit.MILLISECONDS.toNanos(stuckAfterMs)) {
				run.told = true
				tell = true
			}
			run.interrupt(run.id)
			// Only then: an interrupt would close a file or connection that the app reads through a channel.
			if (run.thread.state == Thread.State.WAITING || run.thread.state == Thread.State.TIMED_WAITING) {
				run.woken = true
				run.thread.interrupt()
			}
		}
		timer.schedule({ end(run, reason) }, RETRY_MS, TimeUnit.MILLISECONDS)
		if (first && reason == Why.LATE) late(run.breakpointId, ConditionTooSlowException(run.limitMs).message!!)
		if (tell) {
			val limitMs = if (reason == Why.LATE) run.limitMs else 0
			notice(ConditionNotice(run.breakpointId, limitMs, run.thread.name, true, placeOf(run.thread.stackTrace)))
		}
	}

	companion object {
		private const val RETRY_MS = 100L
		private const val DEBUGGER = "org.appdevforall.sqlitedebugger."

		/** Not the app's own code. */
		private val LIBRARIES =
			listOf("java.", "javax.", "jdk.", "sun.", "dalvik.", "libcore.", "android.", "androidx.", "com.android.", "kotlin.") +
				listOf("kotlinx.", "io.requery.", DEBUGGER)

		/** The app's own code nearest the top of a [trace], above the debugger's that evaluates the condition; null if there is none. */
		fun placeOf(trace: Array<StackTraceElement>): String? {
			val own = trace.takeWhile { !it.className.startsWith(DEBUGGER) || it.className == LoopChecks::class.java.name }
			if (own.size == trace.size) return null
			val frame = own.find { f -> LIBRARIES.none(f.className::startsWith) } ?: return null
			val line = frame.fileName?.let { if (frame.lineNumber > 0) "($it:${frame.lineNumber})" else "($it)" }.orEmpty()
			return "${frame.className.substringAfterLast('.')}.${frame.methodName}$line"
		}
	}
}
