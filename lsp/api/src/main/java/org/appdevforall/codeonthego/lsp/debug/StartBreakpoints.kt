package org.appdevforall.codeonthego.lsp.debug

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointDefinition
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("StartBreakpoints")

/**
 * How long to wait for a just-attached client's breakpoints before releasing its app. The target
 * runtime's start gate lets the app go on by itself after 5 seconds, so waiting longer gains nothing.
 */
val START_BREAKPOINTS_TIMEOUT = 5.seconds

/**
 * Set the breakpoints of a client that has just attached, then release its app from the start
 * gate ([IDebugAdapter.releaseStart]) exactly once, whether the request succeeds, fails,
 * times out, or the job is cancelled before or while it runs, so the app is never left waiting.
 *
 * @param client The client that attached.
 * @param timeout How long to wait for the breakpoints before releasing the VM.
 * @param breakpoints The breakpoints to set, read when the job runs.
 * @return The job, which never fails.
 */
fun CoroutineScope.launchStartBreakpoints(
	client: RemoteClient,
	timeout: Duration = START_BREAKPOINTS_TIMEOUT,
	breakpoints: () -> List<BreakpointDefinition>,
): Job {
	val job =
		launch {
			try {
				// Outside this job: a JDI call blocks without checking for cancellation, and a
				// child would keep this job, and so the release below, waiting for it.
				val request =
					CoroutineScope(coroutineContext.minusKey(Job)).async {
						try {
							client.adapter.setBreakpoints(BreakpointRequest(client, breakpoints()))
						} catch (e: CancellationException) {
							throw e
						} catch (e: Exception) {
							// Here, since nobody awaits it any more after the timeout.
							logger.error("Failed to set breakpoints in '{}'", client.name, e)
							throw e
						}
					}
				val response = withTimeout(timeout) { request.await() }
				logger.debug("start breakpoints: {}", response.results)
			} catch (e: TimeoutCancellationException) {
				logger.warn("Breakpoints not set within {}; letting '{}' run", timeout, client.name)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				// Logged where it failed.
			}
		}

	// Runs once however the job ends, including cancelled before it started.
	job.invokeOnCompletion {
		try {
			client.adapter.releaseStart(client)
		} catch (e: Exception) {
			logger.error("Failed to release '{}' from its start gate", client.name, e)
		}
	}
	return job
}
