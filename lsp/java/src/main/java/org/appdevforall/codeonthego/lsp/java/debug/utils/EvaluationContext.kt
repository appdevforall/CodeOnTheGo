package org.appdevforall.codeonthego.lsp.java.debug.utils

import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InvalidStackFrameException
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

internal typealias Evaluator<R> = suspend () -> R

private sealed interface EvaluationMessage {
	data class EvaluateRequest<R>(
		val thread: ThreadReference,
		val evaluator: Evaluator<R>,
		val deferred: CompletableDeferred<R?>,
		val id: Long = Companion.id.getAndIncrement(),
	) : EvaluationMessage {
		companion object {
			private val id = AtomicLong(0)
		}
	}

	data class CancelPending(
		val thread: ThreadReference? = null,
	) : EvaluationMessage

	data object Shutdown : EvaluationMessage
}

class EvaluationContext(
	private val maxWaitMs: Long = MAX_WAIT_MS,
) : AutoCloseable {
	companion object {
		private val logger = LoggerFactory.getLogger(EvaluationContext::class.java)

		private const val MAX_WAIT_MS = 2_000L
	}

	/** Held while an evaluator runs, and while [whenIdle] acts. */
	private val running = Mutex()

	/** Guards the three fields below. */
	private val methodLock = Any()

	/** The stopped thread in which [invoke] runs a method of the app now. */
	private var invoking: ThreadReference? = null

	/** Whether [invoking] stopped in that method, for example at a breakpoint. */
	private var stoppedInMethod = false

	/** Whether [invoking] was told to go on before that method ended. */
	private var goOnAfterMethod = false

	/** How often [onStop] was called. */
	@Volatile
	var stops = 0
		private set

	override fun close() {
		evaluationActor.trySend(EvaluationMessage.Shutdown)
		evaluationActor.close()
	}

	/**
	 * Runs [call], which calls a method of the app in the stopped [thread]. The VM lets the thread go
	 * on for that, and stops it again when the method ends. If [goOn] came in between, that stop would
	 * undo it and the app would hang (ADFA-7857), so the thread then goes on once more.
	 */
	fun <R> invoke(
		thread: ThreadReference,
		call: () -> R,
	): R {
		synchronized(methodLock) {
			invoking = thread
			stoppedInMethod = false
			goOnAfterMethod = false
		}
		try {
			return call()
		} finally {
			synchronized(methodLock) {
				invoking = null
				if (goOnAfterMethod) {
					runCatching { thread.resume() }
						.onFailure { logger.warn("A thread could not go on after a method that it ran", it) }
				}
			}
		}
	}

	/** Tells that [thread] stopped. Call it before anybody hears of the stop. */
	fun onStop(thread: ThreadReference) {
		synchronized(methodLock) {
			stops++
			if (thread == invoking) {
				stoppedInMethod = true
				goOnAfterMethod = false
			}
		}
	}

	/** Runs [resume], which lets [thread] go on, or the whole app if it is null. Drops its pending requests. */
	fun goOn(
		thread: ThreadReference?,
		resume: () -> Unit,
	) {
		evaluationActor.trySend(EvaluationMessage.CancelPending(thread))
		synchronized(methodLock) {
			val inMethod =
				invoking?.let {
					// A suspended thread has left the method already, and only its result is on the way. Unless it
					// stopped in the method, or a pause came after it was told to go on.
					(thread == null || thread == it) && (stoppedInMethod || goOnAfterMethod || !it.isSuspended)
				} == true
			resume()
			if (inMethod) {
				stoppedInMethod = false
				goOnAfterMethod = true
			}
		}
	}

	/**
	 * Runs [action] while no evaluator runs. Until then a stopped thread can be in a method that
	 * [invoke] runs, where the VM counts it as running and a step would start in the wrong place.
	 *
	 * Does not wait when the thread stopped in such a method: the evaluator ends only after the user
	 * lets it go on.
	 *
	 * @return the result of [action], or null if an evaluator still runs after [maxWaitMs].
	 */
	suspend fun <R : Any> whenIdle(action: () -> R): R? {
		fun stoppedInMethod() = synchronized(methodLock) { stoppedInMethod }

		var locked = false
		try {
			if (!stoppedInMethod()) {
				withTimeoutOrNull(maxWaitMs) {
					running.lock()
					locked = true
				}
				if (!locked && !stoppedInMethod()) return null
			}
			return action()
		} finally {
			if (locked) running.unlock()
		}
	}

	private val sequentialDispatcher = Dispatchers.IO.limitedParallelism(1)

	@OptIn(ObsoleteCoroutinesApi::class, ExperimentalCoroutinesApi::class)
	private val evaluationActor =
		CoroutineScope(sequentialDispatcher).actor<EvaluationMessage>(
			capacity = Channel.UNLIMITED,
		) {
			val threadBatches =
				mutableMapOf<ThreadReference, MutableList<EvaluationMessage.EvaluateRequest<*>>>()

			for (message in channel) {
				when (message) {
					is EvaluationMessage.EvaluateRequest<*> -> {
						threadBatches.getOrPut(message.thread) { mutableListOf() }.add(message)
						delay(10) // Small delay to allow batching

						if (channel.isEmpty) {
							processBatches(threadBatches)
						}
					}

					is EvaluationMessage.CancelPending -> {
						dropPendingRequests(threadBatches, message.thread)
						// Other threads' batches may have been deferred behind this message.
						if (channel.isEmpty) {
							processBatches(threadBatches)
						}
					}

					is EvaluationMessage.Shutdown -> {
						cancelPendingRequests(threadBatches)
						break
					}
				}
			}
		}

	suspend fun <R> evaluate(
		thread: ThreadReference,
		evaluator: Evaluator<R>,
	): R? {
		val deferred = CompletableDeferred<R?>()
		val request = EvaluationMessage.EvaluateRequest(thread, evaluator, deferred)

		val sendResult = evaluationActor.trySend(request)
		if (sendResult.isFailure) {
			return null
		}
		return deferred.await()
	}

	private suspend fun processBatches(threadBatches: MutableMap<ThreadReference, MutableList<EvaluationMessage.EvaluateRequest<*>>>) {
		try {
			threadBatches.forEach { (thread, requests) ->
				if (requests.isNotEmpty()) {
					processBatchForThread(thread, requests)
					requests.clear()
				}
			}
		} catch (e: CancellationException) {
			threadBatches.values.forEach { requests ->
				requests.forEach { it.deferred.complete(null) }
				requests.clear()
			}
			throw e
		} catch (e: Throwable) {
			logger.error("Failed to process evaluator batches", e)
		}
	}

	private suspend fun processBatchForThread(
		thread: ThreadReference,
		requests: List<EvaluationMessage.EvaluateRequest<*>>,
	) {
		val threadName = runCatching { thread.name() }.getOrDefault("<unknown>")
		logger.debug(
			"Processing batch of {} requests for thread {}",
			requests.size,
			threadName,
		)

		// Ensure thread is still suspended
		val isSuspended = runCatching { thread.isSuspended }.getOrDefault(false)
		if (!isSuspended) {
			logger.warn("Thread {} is not suspended, skipping batch of {} requests", threadName, requests.size)
			requests.forEach { request ->
				request.deferred.complete(null)
			}
			return
		}

		// Process each request sequentially
		requests.forEach { request -> running.withLock { process(thread, threadName, request) } }
	}

	private suspend fun process(
		thread: ThreadReference,
		threadName: String,
		request: EvaluationMessage.EvaluateRequest<*>,
	) {
		if (!runCatching { thread.isSuspended }.getOrDefault(false)) {
			logger.warn("Thread {} resumed during batch, skipping remaining request", threadName)
			request.deferred.complete(null)
			return
		}

		try {
			@Suppress("UNCHECKED_CAST")
			val typedRequest = request as EvaluationMessage.EvaluateRequest<Any?>
			val result = typedRequest.evaluator()
			typedRequest.deferred.complete(result)
		} catch (e: CancellationException) {
			request.deferred.cancel(e)
			throw e
		} catch (e: Exception) {
			when (e) {
				is InvalidStackFrameException,
				is IncompatibleThreadStateException,
				is ObjectCollectedException,
				is VMDisconnectedException,
				-> {
					logger.warn("Skipping stale evaluation for thread {}: {}", threadName, e.message)
				}

				else -> {
					logger.error("Failed to execute evaluation for thread {}", threadName, e)
				}
			}
			request.deferred.complete(null)
		}
	}

	private fun dropPendingRequests(
		threadBatches: MutableMap<ThreadReference, MutableList<EvaluationMessage.EvaluateRequest<*>>>,
		targetThread: ThreadReference?,
	) {
		if (targetThread != null) {
			val requests = threadBatches.remove(targetThread) ?: return
			if (requests.isNotEmpty()) {
				logger.debug("Dropping {} pending evaluation requests for resumed thread", requests.size)
				requests.forEach { it.deferred.complete(null) }
			}
		} else {
			val totalDropped = threadBatches.values.sumOf { it.size }
			if (totalDropped > 0) {
				logger.debug("Dropping {} pending evaluation requests across all threads", totalDropped)
			}
			threadBatches.values.forEach { requests ->
				requests.forEach { it.deferred.complete(null) }
			}
			threadBatches.clear()
		}
	}

	private fun cancelPendingRequests(threadBatches: MutableMap<ThreadReference, MutableList<EvaluationMessage.EvaluateRequest<*>>>) {
		logger.debug("Cancelling pending evaluation requests")
		val cancellationException = CancellationException("EvaluationContext is shutting down")
		threadBatches.values.forEach { requests ->
			requests.forEach { request ->
				request.deferred.cancel(cancellationException)
			}
		}

		val totalCancelled = threadBatches.values.sumOf { it.size }
		if (totalCancelled > 0) {
			logger.debug(
				"Cancelled {} pending evaluation requests due to shutdown",
				totalCancelled,
			)
		}

		threadBatches.clear()
	}
}
