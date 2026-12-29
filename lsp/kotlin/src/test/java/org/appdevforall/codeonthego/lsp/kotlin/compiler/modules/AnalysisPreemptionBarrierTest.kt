package org.appdevforall.codeonthego.lsp.kotlin.compiler.modules

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * An edit's write must not wait behind a running or queued analysis: while
 * [AnalysisScheduler.preemptingAnalysis] runs, the holder is preempted and every other requester
 * leaves with [AnalysisPreemptedException], releasing the read lock the write needs.
 */
class AnalysisPreemptionBarrierTest {
	private fun checker() = ScheduledCancelChecker(ICancelChecker.NOOP)

	@Test(timeout = 10_000)
	fun `raising the barrier preempts the running holder`() {
		val held = CountDownLatch(1)
		val release = CountDownLatch(1)
		val preempted = CountDownLatch(1)
		val holder =
			thread {
				AnalysisScheduler.withLock(AnalysisPriority.INDEXING, checker(), onPreempt = { preempted.countDown() }) {
					held.countDown()
					release.await(5, SECONDS)
				}
			}
		try {
			assertThat(held.await(5, SECONDS)).isTrue()

			AnalysisScheduler.preemptingAnalysis { }

			assertThat(preempted.await(1, SECONDS)).isTrue()
		} finally {
			release.countDown()
			holder.join()
		}
	}

	@Test(timeout = 10_000)
	fun `a requester waiting for the lock leaves when the barrier goes up`() {
		val held = CountDownLatch(1)
		val release = CountDownLatch(1)
		// The waiter preempts the INDEXING holder from inside acquire's loop, so this marks it queued.
		val waiterQueued = CountDownLatch(1)
		val waiterThrew = CountDownLatch(1)
		val waiterError = AtomicReference<Throwable?>()
		val holder =
			thread {
				AnalysisScheduler.withLock(AnalysisPriority.INDEXING, checker(), onPreempt = { waiterQueued.countDown() }) {
					held.countDown()
					release.await(5, SECONDS)
				}
			}
		var waiter: Thread? = null
		try {
			assertThat(held.await(5, SECONDS)).isTrue()
			waiter =
				thread {
					try {
						AnalysisScheduler.withLock(AnalysisPriority.DIAGNOSTICS, checker(), onPreempt = {}) { }
					} catch (e: Throwable) {
						waiterError.set(e)
						waiterThrew.countDown()
					}
				}
			assertThat(waiterQueued.await(5, SECONDS)).isTrue()

			val waiterLeft = AnalysisScheduler.preemptingAnalysis { waiterThrew.await(1, SECONDS) }

			assertThat(waiterLeft).isTrue()
			assertThat(waiterError.get()).isInstanceOf(AnalysisPreemptedException::class.java)
		} finally {
			release.countDown()
			holder.join()
			waiter?.join()
		}
	}

	@Test(timeout = 10_000)
	fun `requests after the barrier comes down proceed normally`() {
		AnalysisScheduler.preemptingAnalysis { }

		val result = AnalysisScheduler.withLock(AnalysisPriority.INTERACTIVE, checker(), onPreempt = {}) { 42 }

		assertThat(result).isEqualTo(42)
	}

	@Test(timeout = 10_000)
	fun `the barrier is lowered when preempting the holder throws`() {
		val held = CountDownLatch(1)
		val release = CountDownLatch(1)
		val holder =
			thread {
				AnalysisScheduler.withLock(
					AnalysisPriority.INDEXING,
					checker(),
					onPreempt = { throw IllegalStateException("onPreempt failed") },
				) {
					held.countDown()
					release.await(5, SECONDS)
				}
			}
		try {
			assertThat(held.await(5, SECONDS)).isTrue()
			val failure = runCatching { AnalysisScheduler.preemptingAnalysis { } }.exceptionOrNull()

			assertThat(failure).hasMessageThat().isEqualTo("onPreempt failed")
		} finally {
			release.countDown()
			holder.join()
		}

		val result = AnalysisScheduler.withLock(AnalysisPriority.INTERACTIVE, checker(), onPreempt = {}) { 42 }

		assertThat(result).isEqualTo(42)
	}

	@Test(timeout = 10_000)
	fun `the barrier is lowered when the block throws`() {
		val failure = runCatching { AnalysisScheduler.preemptingAnalysis { throw IllegalStateException("block failed") } }.exceptionOrNull()

		assertThat(failure).hasMessageThat().isEqualTo("block failed")

		val result = AnalysisScheduler.withLock(AnalysisPriority.INTERACTIVE, checker(), onPreempt = {}) { 42 }

		assertThat(result).isEqualTo(42)
	}

	@Test(timeout = 10_000)
	fun `a retry rejected by an edit's barrier waits for the barrier instead of spending the retry on it`() {
		val raised = CountDownLatch(1)
		val firstAttemptRejected = CountDownLatch(1)
		val barrier =
			thread {
				AnalysisScheduler.preemptingAnalysis {
					raised.countDown()
					firstAttemptRejected.await(5, SECONDS)
					// Held past the rejection so an immediate retry would meet the same barrier.
					Thread.sleep(200)
				}
			}
		try {
			assertThat(raised.await(5, SECONDS)).isTrue()

			val result =
				retryingOnPreemption(ICancelChecker.NOOP, "barrier retry") { checker ->
					try {
						AnalysisScheduler.withLock(AnalysisPriority.INTERACTIVE, checker, onPreempt = {}) { 42 }
					} catch (e: AnalysisPreemptedException) {
						firstAttemptRejected.countDown()
						throw e
					}
				}

			assertThat(result).isEqualTo(42)
		} finally {
			firstAttemptRejected.countDown()
			barrier.join()
		}
	}
}
