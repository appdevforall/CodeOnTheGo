/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.tasks

import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.appdevforall.codeonthego.utils.flashProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.InterruptedIOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * An [ICancelChecker] which when cancelled, cancels the corresponding [Job].
 */
class JobCancelChecker @JvmOverloads constructor(
	job: Job? = null
) : ICancelChecker.Default() {

	/**
	 * The job this checker follows. Cancelling the job cancels the checker, so
	 * [isCancelled] and [invokeOnCancel] listeners see cancellations that did not
	 * originate from [cancel].
	 */
	var job: Job? = null
		set(value) {
			field = value
			// onCancelling: the analysis to abort runs synchronously inside the job body,
			// so waiting for completion would signal only after that work finished.
			// Also fires on failure, which is intended: a failed job's work is over.
			@OptIn(InternalCoroutinesApi::class)
			value?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
				if (cause != null) cancel()
			}
		}

	init {
		this.job = job
	}

	override fun cancel() {
		val cancelled = job
		// The flag goes up before the job is detached, so abortIfCancelled never sees neither.
		super.cancel()
		cancelled?.cancel("Cancelled by user")
		job = null
	}

	override fun abortIfCancelled() {
		// The flag first: cancellation is terminal even if an active job was assigned after it.
		super.abortIfCancelled()
		job?.ensureActive()
	}
}

/**
 * Create an [ICancelChecker] for the current [Job].
 */
suspend fun createJobCancelChecker() = JobCancelChecker(currentCoroutineContext()[Job])

/**
 * Calls [CoroutineScope.cancel] only if a job is active in the scope.
 *
 * @param message Optional message describing the cause of the cancellation.
 * @param cause Optional cause of the cancellation.
 * @see cancelIfActive
 */
fun CoroutineScope.cancelIfActive(message: String, cause: Throwable? = null) =
	cancelIfActive(CancellationException(message, cause))

/**
 * Calls [CoroutineScope.cancel] only if a job is active in the scope.
 *
 * @param exception Optional cause of the cancellation.
 */
fun CoroutineScope.cancelIfActive(exception: CancellationException? = null) {
	val job = coroutineContext[Job]
	job?.cancel(exception)
}

suspend fun ensureCoroutineContextActive() = currentCoroutineContext().ensureActive()

/**
 * Launches a new coroutine without blocking the current thread. This method shows a progress
 * indicator using [Flashbar] while the [action] is being executed. The [Flashbar] is automatically
 * dismissed after the action completes, no matter if it fails or succeeds.
 *
 * @param configureFlashbar A function to configure the [Flashbar.Builder] as necessary.
 * @param invokeOnCompletion A function which is called when the job completes, fails or is cancelled.
 * This function must follow [Job.invokeOnCompletion]'s contract.
 * @param action The action to be executed.
 * @see CoroutineScope.launch
 */
suspend inline fun doAsyncWithProgress(
	context: CoroutineContext = EmptyCoroutineContext,
	start: CoroutineStart = CoroutineStart.DEFAULT,
	crossinline configureFlashbar: (Flashbar.Builder, ICancelChecker) -> Unit = { _, _ -> },
	crossinline invokeOnCompletion: (Throwable?) -> Unit = {},
	crossinline action: suspend CoroutineScope.(flashbar: Flashbar, cancelChecker: ICancelChecker) -> Unit
): Job? = coroutineScope {
	val cancelChecker = JobCancelChecker()
	val flashbar = flashProgress {
		configureFlashbar(this, cancelChecker)
	}

	if (flashbar == null) {
		return@coroutineScope null
	}

	val job = launch(context = context, start = start) {
		cancelChecker.job = coroutineContext[Job]
		action(flashbar, cancelChecker)
	}

	job.invokeOnCompletion { throwable ->
		launch(context = Dispatchers.Main.immediate) {
			flashbar.dismiss()
		}

		invokeOnCompletion(throwable)
	}

	return@coroutineScope job
}

/**
 * Runs the given [action] and re-throws the [Throwable] if this [Throwable] is thrown for
 * cancellation or interruption purposes.
 *
 * @param action The action to run if this [Throwable] was cancelled or interrupted.
 */
inline fun Throwable.ifCancelledOrInterrupted(suppress: Boolean = false, action: () -> Unit) {
	when (this) {
		is CancellationException,
		is InterruptedException,
		is InterruptedIOException -> {
			action()
			if (!suppress) {
				throw this
			}
		}
	}
}
