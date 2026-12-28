package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InternalException
import com.sun.jdi.InvocationException
import com.sun.jdi.ThreadGroupReference
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ADFA-7857. The debugged app is a model that counts suspends as the VM does: each stop suspends every
 * thread once, and a method that the debugger runs lets its thread go on and suspends it at the end.
 */
@RunWith(JUnit4::class)
class RunControlTest {
	private inner class AppThread(
		id: Long,
	) {
		val suspends = AtomicInteger()
		val ref =
			fake<ThreadReference>(
				"uniqueID" to { id },
				"threadGroup" to { fake<ThreadGroupReference>() },
				"isSuspended" to { suspends.get() > 0 },
				"resume" to { goOn() },
			)

		fun goOn() {
			suspends.updateAndGet { maxOf(0, it - 1) }
		}
	}

	private val a = AppThread(1)
	private val b = AppThread(2)
	private val threadState = ThreadState(fake<VirtualMachine>("allThreads" to { listOf(a.ref, b.ref) })).apply { initThreads() }
	private val control = RunControl(threadState, maxWaitMs = 300)
	private val pool = Executors.newCachedThreadPool()

	private val methodRuns = CountDownLatch(1)
	private val methodCanEnd = CountDownLatch(1)

	@After
	fun tearDown() {
		methodCanEnd.countDown()
		pool.shutdownNow()
	}

	@Test
	fun `a step waits for the method that runs in its thread`() {
		val stop = stopIn(a)
		val method = runMethod(a)

		val step = pool.submit<Boolean> { step(stop) }
		Thread.sleep(50)
		assertThat(step.isDone).isFalse()
		methodCanEnd.countDown()

		assertThat(step.result()).isTrue()
		method.result()
		assertThat(a.suspends.get()).isEqualTo(0)
	}

	@Test
	fun `a step does not start when the method takes too long`() {
		val stop = stopIn(a)
		val method = runMethod(a)

		assertThat(step(stop)).isFalse()

		methodCanEnd.countDown()
		method.result()
		assertThat(a.suspends.get()).isEqualTo(1)
		assertThat(step(stop)).isTrue()
	}

	@Test
	fun `a step does not start when another thread stops during the wait`() {
		val stop = stopIn(a)
		runMethod(a)
		val step = pool.submit<Boolean> { step(stop) }
		Thread.sleep(50)

		stopIn(b)

		assertThat(step.result()).isFalse()
		assertThat(threadState.current?.thread === b.ref).isTrue()
	}

	@Test
	fun `a step does not start from a later stop of the same thread`() {
		val stop = stopIn(a)
		runMethod(a)
		val step = pool.submit<Boolean> { step(stop) }
		Thread.sleep(50)

		stopIn(a)

		assertThat(step.result()).isFalse()
		assertThat(a.suspends.get()).isEqualTo(1)
	}

	@Test
	fun `a step does not start after a resume`() {
		val stop = stopIn(a)
		runMethod(a)
		val step = pool.submit<Boolean> { step(stop) }
		Thread.sleep(50)

		resume()

		assertThat(step.result()).isFalse()
	}

	@Test
	fun `the second of two taps does not start a step`() {
		val stop = stopIn(a)

		assertThat(step(stop)).isTrue()
		assertThat(step(stop)).isFalse()
		stopIn(a)
		assertThat(step(stop)).isFalse()
	}

	@Test
	fun `a step in one thread does not wait for a method in another`() {
		stopIn(a)
		val method = runMethod(a)
		resume()

		// It stops thread A in the middle of its method.
		val stop = stopIn(b)
		assertThat(step(stop)).isTrue()

		assertThat(b.suspends.get()).isEqualTo(0)
		assertThat(method.isDone).isFalse()
	}

	@Test
	fun `the app runs after a resume during a method`() {
		stopIn(a)
		val method = runMethod(a)

		assertThat(resume()).isTrue()
		methodCanEnd.countDown()

		method.result()
		assertThat(listOf(a, b).map { it.suspends.get() }).containsExactly(0, 0)
	}

	@Test
	fun `the app runs after a resume during a method that throws`() {
		stopIn(a)
		val method = runMethod(a) { throw InvocationException(null) }

		resume()
		methodCanEnd.countDown()

		assertThat(runCatching { method.result() }.isFailure).isTrue()
		assertThat(a.suspends.get()).isEqualTo(0)
	}

	@Test
	fun `the app runs after a pause and a resume during a method`() {
		stopIn(a)
		val method = runMethod(a)

		resume()
		suspendAll()
		resume()
		methodCanEnd.countDown()

		method.result()
		assertThat(listOf(a, b).map { it.suspends.get() }).containsExactly(0, 0)
	}

	@Test
	fun `the app runs after a resume at a stop in a method`() {
		stopIn(a)
		val method = runMethod(a)

		// It suspends every other thread for the second time.
		stopIn(a)
		resume()
		methodCanEnd.countDown()

		method.result()
		assertThat(listOf(a, b).map { it.suspends.get() }).containsExactly(0, 0)
	}

	@Test
	fun `a step at a stop in a method does not wait, and the thread goes on after the method`() {
		stopIn(a)
		val method = runMethod(a)

		assertThat(step(stopIn(a))).isTrue()
		methodCanEnd.countDown()

		method.result()
		assertThat(a.suspends.get()).isEqualTo(0)
	}

	@Test
	fun `the app runs after a resume that comes before the method has begun`() {
		stopIn(a)
		val asked = CountDownLatch(1)
		val begin = CountDownLatch(1)
		val method =
			pool.submit {
				control.invoke(a.ref) {
					asked.countDown()
					begin.await()
					a.goOn()
					Thread.sleep(50)
					a.suspends.incrementAndGet()
				}
			}
		asked.await()

		val resume = pool.submit<Boolean> { resume() }
		Thread.sleep(50)
		begin.countDown()

		assertThat(resume.result()).isTrue()
		method.result()
		assertThat(listOf(a, b).map { it.suspends.get() }).containsExactly(0, 0)
	}

	@Test
	fun `the next stop stands when a resume comes after the end of the method but before its result`() {
		stopIn(a)
		val ended = CountDownLatch(1)
		val resultArrives = CountDownLatch(1)
		val method =
			pool.submit {
				control.invoke(a.ref) {
					ended.countDown()
					resultArrives.await()
				}
			}
		ended.await()

		val resume =
			pool.submit<Boolean> {
				control.resume {
					listOf(a, b).forEach { it.goOn() }
					// The app runs into its next breakpoint at once. The debugger hears of it later.
					suspendAll()
				}
			}
		Thread.sleep(50)
		resultArrives.countDown()

		assertThat(resume.result()).isTrue()
		method.result()
		assertThat(listOf(a, b).map { it.suspends.get() }).containsExactly(1, 1)
	}

	@Test
	fun `a method that could not run does not let the thread go on again`() {
		stopIn(a)
		val method = runMethod(a) { throw IncompatibleThreadStateException() }

		resume()
		methodCanEnd.countDown()

		runCatching { method.result() }
		assertThat(a.suspends.get()).isEqualTo(1)
	}

	@Test
	fun `a resume does nothing when the app stopped again before it`() {
		stopIn(a)
		val asked = CountDownLatch(1)
		val method =
			pool.submit {
				control.invoke(a.ref) {
					asked.countDown()
					methodCanEnd.await()
				}
			}
		asked.await()

		val resume = pool.submit<Boolean> { resume() }
		Thread.sleep(50)
		stopIn(b)

		assertThat(resume.result()).isFalse()
		assertThat(threadState.current?.thread === b.ref).isTrue()
		methodCanEnd.countDown()
		method.result()
	}

	@Test
	fun `the stop is known again when the app cannot go on`() {
		val stop = stopIn(a)

		assertThat(runCatching { control.resume { throw InternalException() } }.isFailure).isTrue()

		assertThat(threadState.current === stop.thread).isTrue()
	}

	private fun stopIn(thread: AppThread): RunControl.Stop {
		suspendAll()
		control.stopped(thread.ref)
		return control.currentStop!!
	}

	private fun suspendAll() = listOf(a, b).forEach { it.suspends.incrementAndGet() }

	private fun resume() = control.resume { listOf(a, b).forEach { it.goOn() } }

	private fun step(stop: RunControl.Stop) =
		control.step(stop) {
			threadState.invalidateAll()
			stop.thread.thread.resume()
			true
		}

	/** Runs a method in [thread] until [methodCanEnd]. It ends only when the thread is not suspended. */
	private fun runMethod(
		thread: AppThread,
		end: () -> Unit = {},
	): Future<*> =
		pool
			.submit {
				control.invoke(thread.ref) {
					thread.goOn()
					methodRuns.countDown()
					methodCanEnd.await()
					while (thread.suspends.get() > 0) Thread.sleep(5)
					thread.suspends.incrementAndGet()
					end()
				}
			}.also { methodRuns.await() }

	private fun <R> Future<R>.result(): R = get(10, TimeUnit.SECONDS)
}
