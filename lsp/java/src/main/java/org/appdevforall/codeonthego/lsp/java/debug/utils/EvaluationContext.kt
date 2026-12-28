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

	/** Held while an evaluator runs, and while the app is told to go on. */
	private val running = Mutex()

	/** The thread whose evaluator runs now. */
	@Volatile
	private var evaluating: ThreadReference? = null

	/** Whether [evaluating] was told to go on before its evaluator ended. */
	@Volatile
	private var goOnAfterEvaluation = false

	override fun close() {
		evaluationActor.trySend(EvaluationMessage.Shutdown)
		evaluationActor.close()
	}

	/**
	 * Runs [resume], which lets [thread] go on, or the whole app if it is null. Drops the pending
	 * requests first, and waits for the evaluator that runs now.
	 *
	 * An evaluator can call a method of the app in the stopped thread. The VM stops the thread again
	 * when that method ends, so a resume before that is lost and the thread hangs (ADFA-7857).
	 *
	 * Such a method can also wait for another stopped thread and never end. So after [maxWaitMs] this
	 * runs [resume] anyway, and the thread is told to go on again when its evaluator ends.
	 */
	suspend fun <R> resumeAfterEvaluation(
		thread: ThreadReference?,
		resume: () -> R,
	): R {
		evaluationActor.trySend(EvaluationMessage.CancelPending(thread))
		var locked = false
		try {
			withTimeoutOrNull(maxWaitMs) {
				running.lock()
				locked = true
			}
			if (!locked) {
				logger.warn("An evaluation still runs after {} ms; resuming anyway", maxWaitMs)
				if (thread == null || thread == evaluating) goOnAfterEvaluation = true
			}
			return resume()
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

		goOnAfterEvaluation = false
		evaluating = thread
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
		} finally {
			evaluating = null
			if (goOnAfterEvaluation) {
				runCatching { thread.resume() }
					.onFailure { logger.warn("Thread {} could not go on after an evaluation", threadName, it) }
			}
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
