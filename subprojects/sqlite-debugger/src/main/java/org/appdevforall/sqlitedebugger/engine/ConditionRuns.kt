package org.appdevforall.sqlitedebugger.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A breakpoint's condition did not end in time. */
class ConditionTooSlowException(
	val limitMs: Int,
) : Exception("it did not end within $limitMs ms")

/** The user turned a breakpoint off while its condition ran. */
internal class ConditionStoppedException : Exception("the breakpoint was turned off")

/** What the user should know of a breakpoint's condition that took too long. */
data class ConditionNotice(
	/** One statement's run of the condition: several threads can wait for the same breakpoint's. */
	val runId: Long,
	val breakpointId: Long,
	/** 0 if the user turned the breakpoint off instead. */
	val limitMs: Int,
	val threadName: String,
	/** True if it still runs, though the debugger tried to end it; false once the statement goes on. */
	val stuck: Boolean,
	/** Where the app's code is, as `Names.normalize(Names.kt:42)`, if [stuck] and that is known. */
	val at: String? = null,
	/** It waits for the network, if [stuck]. */
	val network: Boolean = false,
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
	/** A condition has taken too long and may never end. Called once for a run, before the next statement can begin one. Must not wait. */
	private val late: (breakpointId: Long, message: String) -> Unit,
	/** It did not end soon after that or after [stop], and then, or if it took too long, that it has ended. In that order. Must not wait. */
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
	 * @param wanted false if the breakpoint was turned off since it was read.
	 * @throws ConditionStoppedException after [stop].
	 */
	fun run(
		breakpointId: Long,
		limitMs: Int,
		onMainThread: Boolean,
		wanted: () -> Boolean,
		interrupt: (Long) -> Unit,
		work: (Long) -> Boolean,
	): Boolean {
		val run = Run(ids.incrementAndGet(), breakpointId, limitMs, onMainThread, interrupt)
		val wasInterrupted = run.thread.isInterrupted
		runs[run.id] = run
		// A stop before this line did not find it.
		if (!wanted()) {
			runs.remove(run.id)
			throw ConditionStoppedException()
		}
		val timeout = if (limitMs > 0) timer.schedule({ end(run, Why.LATE) }, limitMs.toLong(), TimeUnit.MILLISECONDS) else null
		val result = runCatching { work(run.id) }
		val why =
			synchronized(run) {
				run.over = true
				run.why
			}
		timeout?.cancel(false)
		runs.remove(run.id)
		if (why != null) {
			LoopChecks.clear(run.thread)
			// The app's next wait would end at once.
			if (run.woken) {
				Thread.interrupted()
				if (wasInterrupted) run.thread.interrupt()
			}
		}
		// JavaScript has a limit of its own.
		val slow = if (why == null) result.exceptionOrNull() as? ConditionTooSlowException else null
		slow?.let { late(breakpointId, it.message!!) }
		val endedLimitMs = if (why == Why.LATE) limitMs else slow?.limitMs ?: 0
		if (endedLimitMs > 0 || run.told) notice(ConditionNotice(run.id, breakpointId, endedLimitMs, run.thread.name, false))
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
		synchronized(run) {
			if (run.over) return
			val now = System.nanoTime()
			if (run.why == null) {
				run.why = reason
				run.stoppedNs = now
				LoopChecks.stop(run.thread)
				if (reason == Why.LATE) late(run.breakpointId, ConditionTooSlowException(run.limitMs).message!!)
			} else if (!run.told && now - run.stoppedNs >= TimeUnit.MILLISECONDS.toNanos(stuckAfterMs)) {
				run.told = true
				val limitMs = if (run.why == Why.LATE) run.limitMs else 0
				val trace = run.thread.stackTrace
				notice(ConditionNotice(run.id, run.breakpointId, limitMs, run.thread.name, true, placeOf(trace), usesNetwork(trace)))
			}
			run.interrupt(run.id)
			if (waits(run.thread)) {
				run.woken = true
				run.thread.interrupt()
			}
		}
		timer.schedule({ end(run, reason) }, RETRY_MS, TimeUnit.MILLISECONDS)
	}

	/** Not one that works: an interrupt would close a file or connection that it uses through a channel. ART calls a pause for memory WAITING too. */
	private fun waits(thread: Thread): Boolean {
		if (thread.state != Thread.State.WAITING && thread.state != Thread.State.TIMED_WAITING) return false
		val top = thread.stackTrace.firstOrNull()?.className ?: return false
		return top == "java.lang.Object" || top == "java.lang.Thread" || top.endsWith(".Unsafe")
	}

	companion object {
		private const val RETRY_MS = 100L
		private const val DEBUGGER = "org.appdevforall.sqlitedebugger."

		/** Not the app's own code. */
		private val LIBRARIES =
			listOf("java.", "javax.", "jdk.", "sun.", "dalvik.", "libcore.", "android.", "androidx.", "com.android.", "kotlin.") +
				listOf("kotlinx.", "io.requery.", DEBUGGER)

		/** Whether the thread is in a network call, which only its own timeout ends. */
		fun usesNetwork(trace: Array<StackTraceElement>) =
			trace.take(20).any { it.className.startsWith("java.net.") || it.className.endsWith("SocketInputStream") }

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
