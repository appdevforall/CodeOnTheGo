package org.appdevforall.sqlitedebugger.engine

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A breakpoint's condition did not end in time. */
class ConditionTooSlowException(
	limitMs: Int,
) : Exception("it did not end within $limitMs ms")

/**
 * The time limit of an expression that can call the app's functions (ADFA-7872). It only interrupts SQLite: a Java function can't be
 * ended from outside. JVMTI's StopThread does that, but on Android 9 and 11 it was seen to leave the app's locks held, and to crash it.
 */
internal class ConditionLimit(
	private val limitMs: Int,
) {
	private val timer =
		ScheduledThreadPoolExecutor(1) { task -> Thread(task, "sqlite-debugger-limit").apply { isDaemon = true } }
			.apply { removeOnCancelPolicy = true }

	/**
	 * What [work] returns or throws.
	 *
	 * @param interrupt called on another thread if the time is up, and never after this returns.
	 * @throws ConditionTooSlowException if it took too long, however it ended.
	 */
	fun run(
		interrupt: () -> Unit,
		work: () -> Boolean,
	): Boolean {
		val lock = Any()
		var over = false
		var late = false
		val timeout =
			timer.schedule({
				synchronized(lock) {
					if (!over) {
						late = true
						interrupt()
					}
				}
			}, limitMs.toLong(), TimeUnit.MILLISECONDS)
		val result = runCatching(work)
		synchronized(lock) { over = true }
		timeout.cancel(false)
		if (late) throw ConditionTooSlowException(limitMs)
		return result.getOrThrow()
	}
}
