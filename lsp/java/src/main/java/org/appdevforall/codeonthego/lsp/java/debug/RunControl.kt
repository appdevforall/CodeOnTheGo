package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.InvocationException
import com.sun.jdi.ThreadReference
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Decides when a stopped app may go on. One lock covers all that has to do with it: a stop that is
 * reported, a step, a resume, and the methods of the app that the debugger runs to read a variable.
 *
 * Such a method runs in the stopped thread. The VM lets the thread go on for it, and stops it again
 * when the method ends. A step or a resume in between has no effect, or that stop undoes it, and the
 * app hangs (ADFA-7857).
 */
internal class RunControl(
	private val threadState: ThreadState,
	private val maxWaitMs: Long = MAX_WAIT_MS,
) {
	/** A stop that was reported: the thread, and a number that no later stop has. */
	class Stop(
		val thread: ThreadInfo,
		val number: Int,
	)

	private val lock = ReentrantLock()

	/** Signalled when one of the fields below has changed. */
	private val changed = lock.newCondition()

	/** Goes up with each stop and each resume of the app. */
	private var number = 0

	/** Steps that wait for [invoking]. The next method waits for them. */
	private var waitingSteps = 0

	/** The thread that runs a method for [invoke]. */
	private var invoking: ThreadReference? = null

	/** Whether [invoking] was reported as stopped in that method. */
	private var stoppedInMethod = false

	/** What to do when that method ends, because the app was told to go on before. */
	private var afterMethod: (() -> Unit)? = null

	/** The stop that the user sees, or null when the app runs. */
	val currentStop: Stop?
		get() = lock.withLock { threadState.current?.let { Stop(it, number) } }

	/** Records that [thread] stopped. Call it right before the client hears of the stop, and only then. */
	fun stopped(thread: ThreadReference) =
		lock.withLock {
			number++
			threadState.invalidateAll()
			threadState.setCurrentThread(thread)
			if (thread == invoking) {
				stoppedInMethod = true
				afterMethod = null
			}
			changed.signalAll()
		}

	/** Runs [call], which calls a method of the app in the stopped [thread]. */
	fun <R> invoke(
		thread: ThreadReference,
		call: () -> R,
	): R {
		lock.withLock {
			while (waitingSteps > 0) changed.await()
			invoking = thread
			stoppedInMethod = false
			afterMethod = null
		}
		var methodRan = false
		try {
			return call().also { methodRan = true }
		} catch (e: InvocationException) {
			methodRan = true
			throw e
		} finally {
			lock.withLock {
				val goOn = afterMethod.takeIf { methodRan }
				invoking = null
				stoppedInMethod = false
				afterMethod = null
				goOn?.let { runCatching(it).onFailure { e -> logger.warn("The app could not go on after a method", e) } }
				changed.signalAll()
			}
		}
	}

	/**
	 * Runs [start], which starts a step in the thread of [stop]. Waits first while a method runs in that
	 * thread: the VM counts it as running then, and the step would begin in the wrong place.
	 *
	 * @return whether the step started. It does not when [start] returns false, when the app went on or
	 * stopped again, or when the method takes longer than [maxWaitMs].
	 */
	fun step(
		stop: Stop,
		start: () -> Boolean,
	): Boolean =
		lock.withLock {
			val thread = stop.thread.thread
			waitingSteps++
			try {
				var left = TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
				while (number == stop.number && thread == invoking && !stoppedInMethod) {
					if (left <= 0) return false
					left = changed.awaitNanos(left)
				}
				if (number != stop.number || threadState.current !== stop.thread) return false

				val started = start()
				if (started && thread == invoking) goOnAfterMethod(thread::resume)
				started
			} finally {
				waitingSteps--
				changed.signalAll()
			}
		}

	/**
	 * Runs [resume], which lets the whole app go on. If a method runs, the app goes on once more after it.
	 *
	 * @return false if the app stopped again before it could go on. The user has not seen that stop yet.
	 */
	fun resume(resume: () -> Unit): Boolean =
		lock.withLock {
			val seen = number
			awaitMethodStart()
			if (number != seen) return false
			val stopped = threadState.current
			val thread = invoking
			// A stop in the method suspended every thread a second time, so all of them must go on twice.
			val again = if (stoppedInMethod) resume else thread?.let { it::resume }

			// Before the resume: the app can stop again at once.
			number++
			threadState.invalidateAll()
			try {
				resume()
			} catch (e: Throwable) {
				threadState.setCurrentThreadInfo(stopped)
				throw e
			}
			again?.let(::goOnAfterMethod)
			changed.signalAll()
			true
		}

	private fun goOnAfterMethod(action: () -> Unit) {
		stoppedInMethod = false
		afterMethod = action
	}

	/**
	 * [invoke] has asked for a method, but the thread is still suspended: the method has not begun yet, or
	 * it has ended and the result is on its way. Both last a moment only, and need the opposite.
	 */
	private fun awaitMethodStart() {
		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METHOD_START_MS)
		while (!stoppedInMethod && afterMethod == null && invoking?.isSuspended == true && System.nanoTime() < deadline) {
			changed.await(POLL_MS, TimeUnit.MILLISECONDS)
		}
	}

	private companion object {
		val logger = LoggerFactory.getLogger(RunControl::class.java)

		const val MAX_WAIT_MS = 2_000L
		const val METHOD_START_MS = 200L
		const val POLL_MS = 5L
	}
}
