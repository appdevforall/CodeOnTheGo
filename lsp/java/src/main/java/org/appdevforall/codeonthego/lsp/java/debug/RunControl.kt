package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InvocationException
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Decides when a stopped app may go on. One lock covers all that has to do with it: a stop that is
 * reported, a step, a resume, and the methods of the app that the debugger runs to read a variable.
 *
 * The VM counts how often each thread is suspended. A stop or a pause adds one for every thread, and a
 * resume takes one away. A method of the app runs in a stopped thread: the VM takes one away for it, and
 * adds one again when it ends. So a resume or a step at that time has no effect on the thread, and the
 * app hangs (ADFA-7857).
 */
internal class RunControl(
	private val vm: VirtualMachine,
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

	/** Goes up with each stop, and each time the app goes on. */
	private var number = 0

	/** Steps that wait for [invoking]. The next method waits for them. */
	private var waitingSteps = 0

	/** The thread that runs a method for [invoke]. */
	private var invoking: ThreadReference? = null

	/** Whether [invoking] was reported as stopped in that method. */
	private var stoppedInMethod = false

	/** Whether the app was told to go on while that method ran. Its thread then goes on after it. */
	private var goOnAfterMethod = false

	/** The stop that the user sees, or null when the app runs. */
	val currentStop: Stop?
		get() = lock.withLock { threadState.current?.let { Stop(it, number) } }

	/**
	 * Records that [thread] stopped. Call it right before the client hears of the stop, and only then.
	 *
	 * @return false if the app was told to go on after this stop, but before the debugger heard of it. The
	 * client must not hear of it then.
	 */
	fun stopped(thread: ThreadReference): Boolean =
		lock.withLock {
			if (suspendsOf(thread) == 0) return false
			number++
			threadState.invalidateAll()
			threadState.setCurrentThread(thread)
			if (thread == invoking) stoppedInMethod = true
			changed.signalAll()
			true
		}

	/**
	 * Runs [call], which calls a method of the app in the stopped [thread].
	 *
	 * @throws IncompatibleThreadStateException if the app went on before the method could start.
	 */
	fun <R> invoke(
		thread: ThreadReference,
		call: () -> R,
	): R {
		lock.withLock {
			val asked = number
			while (waitingSteps > 0) changed.await()
			// With no stop on record, the app runs, or has stopped again and the debugger hears of it soon. A
			// method that starts then would hide that stop.
			if (number != asked || threadState.current == null) throw IncompatibleThreadStateException()
			invoking = thread
			stoppedInMethod = false
			goOnAfterMethod = false
		}
		var methodRan = false
		try {
			return call().also { methodRan = true }
		} catch (e: InvocationException) {
			methodRan = true
			throw e
		} finally {
			lock.withLock {
				if (goOnAfterMethod && methodRan) {
					runCatching { thread.resume() }
						.onFailure { logger.warn("A thread could not go on after a method that it ran", it) }
				}
				invoking = null
				stoppedInMethod = false
				goOnAfterMethod = false
				changed.signalAll()
			}
		}
	}

	/**
	 * Starts a step in the thread of [stop]: runs [start], which prepares it and then calls the function
	 * that it gets, to let the app go on. Waits first while a method runs in that thread: the VM counts it
	 * as running then, and the step would begin in the wrong place.
	 *
	 * @return whether the step started. It does not when [start] returns false, when the app went on or
	 * stopped again, or when the method takes longer than [maxWaitMs].
	 */
	fun step(
		stop: Stop,
		start: (goOn: () -> Unit) -> Boolean,
	): Boolean =
		lock.withLock {
			waitingSteps++
			try {
				var left = TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
				while (number == stop.number && stop.thread.thread == invoking && !stoppedInMethod) {
					if (left <= 0) return false
					left = changed.awaitNanos(left)
				}
				awaitMethodStart()
				if (number != stop.number || threadState.current !== stop.thread) return false
				start(::goOn)
			} finally {
				waitingSteps--
				changed.signalAll()
			}
		}

	/**
	 * Lets the app go on. If a method runs, its thread goes on once more when the method ends.
	 *
	 * Does nothing if the app stopped again just before: the user has not seen that stop yet.
	 */
	fun resume() =
		lock.withLock {
			val seen = number
			awaitMethodStart()
			if (number == seen) goOn()
		}

	private fun goOn() {
		val method = invoking
		// The method can end at any time. So stop everything to look, and let nothing go on in between.
		if (method != null) vm.suspend()
		// A stop in a method, or a pause at the time of a stop, has suspended the app more than once.
		val suspends = suspendsOfApp(except = method)
		val inMethod = method != null && isInMethod(method, suspends)

		val stopped = threadState.current
		// First: the app can stop again at once.
		number++
		threadState.invalidateAll()
		try {
			if (method != null) {
				// Make its count the same as the others', so that all threads go on at the same time.
				val own = suspendsOf(method)
				repeat(suspends - own) { method.suspend() }
				repeat(own - suspends) { method.resume() }
			}
			// Not thread by thread: the VM also counts for the whole app, and starts new threads with that count.
			repeat(suspends) { vm.resume() }
		} catch (e: Throwable) {
			threadState.setCurrentThreadInfo(stopped)
			throw e
		}
		if (method != null) {
			stoppedInMethod = false
			goOnAfterMethod = inMethod
		}
		changed.signalAll()
	}

	/**
	 * Whether [thread] is still in the method that [invoke] runs, while everything is suspended. It then has
	 * one suspend less than the others, or as many if it was told to go on during the method. If the method
	 * has ended, and only the result is on its way, it has one more than that.
	 */
	private fun isInMethod(
		thread: ThreadReference,
		suspendsOfOthers: Int,
	): Boolean = suspendsOf(thread) == if (goOnAfterMethod) suspendsOfOthers else suspendsOfOthers - 1

	/** How often the whole app is suspended. All threads have that count, but [except] may not. */
	private fun suspendsOfApp(except: ThreadReference?): Int =
		vm
			.allThreads()
			.asSequence()
			.filter { it != except }
			.map(::suspendsOf)
			.firstOrNull { it > 0 } ?: 1

	/** Zero for a thread that has ended. Not [ThreadReference.isSuspended], which can answer from a cache. */
	private fun suspendsOf(thread: ThreadReference) = runCatching { thread.suspendCount() }.getOrDefault(0)

	/**
	 * [invoke] has asked for a method, but the thread is still suspended: the method has not begun yet, or
	 * it has ended and the result is on its way. Both last a moment only.
	 */
	private fun awaitMethodStart() {
		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(METHOD_START_MS)
		while (!stoppedInMethod && !goOnAfterMethod && System.nanoTime() < deadline) {
			if (suspendsOf(invoking ?: return) == 0) return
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
