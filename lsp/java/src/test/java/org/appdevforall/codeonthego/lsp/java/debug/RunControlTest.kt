package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InternalException
import com.sun.jdi.InvocationException
import com.sun.jdi.ThreadReference
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** ADFA-7857: a stop, a step, a resume and a method that reads a variable, in every order. */
@RunWith(JUnit4::class)
class RunControlTest {
	private val app = FakeApp()
	private val a = app.threads[0]
	private val b = app.threads[1]
	private val threadState = ThreadState(app.vm).apply { initThreads() }
	private val control = RunControl(app.vm, threadState, maxWaitMs = 300)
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

		val step = startUntilItWaits { step(stop) }
		assertThat(step.isDone).isFalse()
		methodCanEnd.countDown()

		assertThat(step.result()).isTrue()
		method.result()
		assertAppRuns()
	}

	@Test
	fun `a step does not start when the method takes too long`() {
		val stop = stopIn(a)
		val method = runMethod(a)

		assertThat(step(stop)).isFalse()

		methodCanEnd.countDown()
		method.result()
		assertThat(app.suspends()).containsExactly(1, 1, 1, 1)
		assertThat(step(stop)).isTrue()
	}

	@Test
	fun `a step does not start from a later stop of the same thread`() {
		val stop = stopIn(a)
		runMethod(a)
		val step = startUntilItWaits { step(stop) }

		stopIn(a)

		assertThat(step.result()).isFalse()
		assertThat(threadState.current?.thread === a.ref).isTrue()
	}

	@Test
	fun `a step does not start after a resume`() {
		val stop = stopIn(a)
		runMethod(a)
		val step = startUntilItWaits { step(stop) }

		control.resume()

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
		control.resume()
		// It stops thread A in the middle of its method.
		val stop = stopIn(b)

		assertThat(step(stop)).isTrue()

		assertThat(method.isDone).isFalse()
		methodCanEnd.countDown()
		method.result()
		assertAppRuns()
	}

	@Test
	fun `the app runs after a step and a resume`() {
		assertThat(step(stopIn(a))).isTrue()
		stopIn(a)

		control.resume()

		assertAppRuns()
	}

	@Test
	fun `the app runs after a resume during a method`() {
		stopIn(a)
		val method = runMethod(a)

		control.resume()
		methodCanEnd.countDown()

		method.result()
		assertAppRuns()
	}

	@Test
	fun `the app runs after a resume during a method that throws`() {
		stopIn(a)
		val method = runMethod(a) { throw InvocationException(null) }

		control.resume()
		methodCanEnd.countDown()

		assertThat(runCatching { method.result() }.isFailure).isTrue()
		assertAppRuns()
	}

	@Test
	fun `the app runs after a pause and a resume during a method`() {
		stopIn(a)
		val method = runMethod(a)

		control.resume()
		app.vm.suspend()
		control.resume()
		methodCanEnd.countDown()

		method.result()
		assertAppRuns()
	}

	@Test
	fun `the app runs after a stop in a method, a resume, a pause and a resume`() {
		stopIn(a)
		val method = runMethod(a)

		stopIn(a)
		control.resume()
		app.vm.suspend()
		control.resume()
		methodCanEnd.countDown()

		method.result()
		assertAppRuns()
	}

	@Test
	fun `a stop in another thread stands after a stop in a method that a resume came before`() {
		stopIn(a)
		val method = runMethod(a)
		control.resume()
		stopIn(a)
		control.resume()

		stopIn(b)
		methodCanEnd.countDown()

		Thread.sleep(50)
		assertThat(app.suspends()).containsExactly(1, 1, 1, 1)
		control.resume()
		method.result()
		assertAppRuns()
	}

	@Test
	fun `a step at a stop in a method does not wait, and the app goes on after the method`() {
		stopIn(a)
		val method = runMethod(a)

		assertThat(step(stopIn(a))).isTrue()
		methodCanEnd.countDown()

		method.result()
		assertAppRuns()
	}

	@Test
	fun `the next stop stands when a resume comes after the end of the method but before its result`() {
		stopIn(a)
		val ended = CountDownLatch(1)
		val resultArrives = CountDownLatch(1)
		val method =
			pool.submit {
				control.invoke(a.ref) {
					app.begin(a)
					check(app.tryEnd(a))
					ended.countDown()
					resultArrives.await()
				}
			}
		ended.await()
		app.afterResume = { app.hit(a) }

		val resume = startUntilItWaits { control.resume() }
		resultArrives.countDown()

		resume.result()
		method.result()
		assertThat(app.suspends()).containsExactly(1, 1, 1, 1)
	}

	@Test
	fun `a method does not start in an app that went on while it waited`() {
		val stop = stopIn(a)
		val first = runMethod(a)
		val step = startUntilItWaits { step(stop) }
		val second = startUntilItWaits { control.invoke(a.ref) { error("ran") } }

		methodCanEnd.countDown()

		first.result()
		assertThat(step.result()).isTrue()
		val failure = runCatching { second.result() }.exceptionOrNull()
		assertThat(failure).hasCauseThat().isInstanceOf(IncompatibleThreadStateException::class.java)
	}

	@Test
	fun `a method left over from the last stop does not hide the next one`() {
		stopIn(a)
		control.resume()
		app.hit(a)

		val failure = runCatching { control.invoke(a.ref) { app.begin(a) } }.exceptionOrNull()

		assertThat(failure).isInstanceOf(IncompatibleThreadStateException::class.java)
		assertThat(control.stopped(a.ref)).isTrue()
		assertThat(app.suspends()).containsExactly(1, 1, 1, 1)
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

		val resume = startUntilItWaits { control.resume() }
		val stop = stopIn(a)

		resume.result()
		assertThat(control.currentStop?.number).isEqualTo(stop.number)
		methodCanEnd.countDown()
		method.result()
	}

	@Test
	fun `a stop that a resume has undone already is not reported`() {
		stopIn(a)
		app.hit(b)

		control.resume()

		assertThat(control.stopped(b.ref)).isFalse()
		assertThat(threadState.current).isNull()
		assertAppRuns()
	}

	@Test
	fun `the stop is known again when the app cannot go on`() {
		val stop = stopIn(a)
		app.afterResume = { throw InternalException() }

		assertThat(runCatching { control.resume() }.isFailure).isTrue()

		assertThat(threadState.current === stop.thread).isTrue()
	}

	/**
	 * Lets the user act, variables be read, and breakpoints be hit, all at once and with random delays. When
	 * all is quiet, the app must be stopped in every thread if a stop is shown, and in none if not.
	 */
	@Test
	fun `the app does what the user sees, whatever comes first`() {
		repeat(300) { seed -> race(Random(seed), "seed $seed") }
	}

	private fun race(
		random: Random,
		name: String,
	) {
		val app = FakeApp()
		val state = ThreadState(app.vm).apply { initThreads() }
		val control = RunControl(app.vm, state, maxWaitMs = 20)
		val events = Executors.newSingleThreadExecutor()
		// Not always over at the end of a turn: a stop in another thread holds the method.
		var reads: Future<*> = CompletableFuture.completedFuture(null)
		val turns = 5
		repeat(turns) { turn ->
			if (state.current == null) {
				val thread = app.threads.random(random)
				check(app.hit(thread))
				events.submit { control.stopped(thread.ref) }.result()
			}
			val shown = control.currentStop!!
			val delays = List(8) { random.nextLong(400_000) }
			val last = turn == turns - 1
			val action = if (last) 0 else random.nextInt(4)
			val next = app.threads.random(random).takeIf { !last && random.nextBoolean() }

			if (reads.isDone) {
				reads = pool.submit { repeat(3) { read(app, control, shown, delays[it], delays[3 + it]) } }
			}
			val user =
				pool.submit {
					spin(delays[6])
					when (action) {
						0 -> control.resume()
						1 -> control.step(shown) { goOn -> true.also { goOn() } }
						2 -> repeat(2) { control.step(shown) { goOn -> true.also { goOn() } } }
						else -> repeat(2) { control.resume() }
					}
				}
			val breakpoint =
				pool.submit {
					val end = System.nanoTime() + 25_000_000
					while (next != null && System.nanoTime() < end) {
						if (app.hit(next)) {
							spin(delays[7])
							events.submit { control.stopped(next.ref) }
							break
						}
					}
				}
			user.result()
			breakpoint.result()
			events.submit { }.result()
			val end = System.nanoTime() + 5_000_000_000
			while (!reads.isDone && !app.holdsMethod() && System.nanoTime() < end) Thread.yield()

			val stopped = state.current != null
			val message = "$name, turn $turn, action $action, next $next, stopped $stopped, suspends ${app.suspends()}"
			assertWithMessage(message).that(app.suspends().all { if (stopped) it > 0 else it == 0 }).isTrue()
			assertWithMessage(message).that(stopped || reads.isDone).isTrue()
			if (next == null && action == 0) assertWithMessage(message).that(stopped).isFalse()
		}
		events.shutdown()
	}

	private fun read(
		app: FakeApp,
		control: RunControl,
		stop: RunControl.Stop,
		delay: Long,
		duration: Long,
	) {
		spin(delay)
		val thread = app.threads.first { it.ref === stop.thread.thread }
		try {
			control.invoke(thread.ref) {
				app.begin(thread)
				spin(duration)
				while (!app.tryEnd(thread)) Thread.sleep(0, 20_000)
			}
		} catch (_: IncompatibleThreadStateException) {
			// The app went on first.
		}
	}

	private fun spin(nanos: Long) {
		val end = System.nanoTime() + nanos
		while (System.nanoTime() < end) Thread.onSpinWait()
	}

	private fun stopIn(thread: FakeApp.AppThread): RunControl.Stop {
		app.vm.suspend()
		check(control.stopped(thread.ref))
		return control.currentStop!!
	}

	private fun step(stop: RunControl.Stop) = control.step(stop) { goOn -> true.also { goOn() } }

	/** Runs a method in [thread] until [methodCanEnd]. It ends only when nothing holds the thread. */
	private fun runMethod(
		thread: FakeApp.AppThread,
		end: () -> Unit = {},
	): Future<*> =
		pool
			.submit {
				control.invoke(thread.ref) {
					app.begin(thread)
					methodRuns.countDown()
					methodCanEnd.await()
					while (!app.tryEnd(thread)) Thread.sleep(2)
					end()
				}
			}.also { methodRuns.await() }

	/** Runs [call] in a thread of its own, and returns once that thread waits for something. */
	private fun <R> startUntilItWaits(call: () -> R): Future<R> {
		val task = FutureTask(call)
		val thread = thread(isDaemon = true) { task.run() }
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TIMED_WAITING) {
			check(!task.isDone && System.nanoTime() < end) { "It did not wait" }
			Thread.sleep(1)
		}
		return task
	}

	private fun assertAppRuns() = assertThat(app.suspends()).containsExactly(0, 0, 0, 0)

	private fun <R> Future<R>.result(): R = get(10, TimeUnit.SECONDS)
}
