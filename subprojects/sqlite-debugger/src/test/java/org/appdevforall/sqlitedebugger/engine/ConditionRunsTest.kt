package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ConditionRunsTest {
	private var wanted = true
	private val interrupts = AtomicInteger()
	private val late = CopyOnWriteArrayList<Pair<Long, String>>()
	private val notices = CopyOnWriteArrayList<ConditionNotice>()
	private val runs = ConditionRuns({ id, message -> late += id to message }, { notices += it }, stuckAfterMs = 150)

	private fun run(
		limitMs: Int,
		work: () -> Boolean,
	) = runs.run(7, limitMs, false, { wanted }, { interrupts.incrementAndGet() }) { work() }

	private fun loop(): Boolean {
		while (true) LoopChecks.check()
	}

	private fun await(condition: () -> Boolean) {
		val deadline = System.nanoTime() + 10_000_000_000
		while (!condition()) {
			check(System.nanoTime() < deadline) { "waited too long" }
			Thread.sleep(5)
		}
	}

	@Test
	fun whatEndsInTimeIsNotInterrupted() {
		assertThat(run(150) { true }).isTrue()
		assertThat(run(150) { false }).isFalse()
		val own = IllegalStateException("its own")
		assertThat(assertThrows(IllegalStateException::class.java) { run(150) { throw own } }).isSameInstanceAs(own)
		// The next statement would get it.
		Thread.sleep(400)
		assertThat(interrupts.get()).isEqualTo(0)
		assertThat(late).isEmpty()
		assertThat(runs.running(7)).isNull()
	}

	@Test
	fun aLoopIsEndedAndTheThreadIsAsBefore() {
		assertThrows(ConditionTooSlowException::class.java) { run(50, ::loop) }
		assertThat(late).containsExactly(7L to "it did not end within 50 ms")
		assertThat(notices.map { it.stuck }).containsExactly(false)
		// Else the app's own loops would throw from now on.
		Thread.sleep(150)
		LoopChecks.check()
	}

	@Test
	fun aWaitIsEndedAndTheNextOneIsNot() {
		assertThrows(ConditionTooSlowException::class.java) {
			run(50) {
				Thread.sleep(60_000)
				true
			}
		}
		assertThat(Thread.currentThread().isInterrupted).isFalse()

		// The app's own interrupt stays.
		Thread.currentThread().interrupt()
		assertThrows(ConditionTooSlowException::class.java) {
			run(50) {
				Thread.interrupted()
				Thread.sleep(60_000)
				true
			}
		}
		assertThat(Thread.interrupted()).isTrue()
	}

	@Test
	fun whatCannotBeEndedIsTurnedOffAndToldOfWhileItRuns() {
		val goOn = CountDownLatch(1)
		val app =
			thread {
				assertThrows(ConditionTooSlowException::class.java) {
					run(50) {
						while (goOn.count > 0) Thread.onSpinWait()
						true
					}
				}
			}
		await { notices.isNotEmpty() }
		// Turned off first: the user may restart the app now.
		assertThat(late).hasSize(1)
		assertThat(notices.single()).isEqualTo(ConditionNotice(1, 7, 50, app.name, true, null))
		assertThat(runs.running(7)!!.ms).isAtLeast(200)
		assertThat(interrupts.get()).isGreaterThan(1)
		goOn.countDown()
		app.join(10_000)
		assertThat(app.isAlive).isFalse()
		assertThat(notices.map { it.stuck }).containsExactly(true, false).inOrder()
		assertThat(late).hasSize(1)
	}

	@Test
	fun withoutALimitItRunsUntilTheUserStopsIt() {
		var thrown: Throwable? = null
		val app = thread { thrown = runCatching { run(0, ::loop) }.exceptionOrNull() }
		await { (runs.running(7)?.ms ?: 0) > 300 }
		runs.stop(8)
		Thread.sleep(150)
		assertThat(app.isAlive).isTrue()
		runs.stop(7)
		app.join(10_000)
		assertThat(thrown).isInstanceOf(ConditionStoppedException::class.java)
		assertThat(late).isEmpty()
		assertThat(notices).isEmpty()
	}

	@Test
	fun oneThatTheUserCouldNotStopIsToldOfWhenItEnds() {
		val goOn = CountDownLatch(1)
		val app = thread { runCatching { run(0) { goOn.await(20, TimeUnit.SECONDS).also { while (goOn.count > 0) Thread.onSpinWait() } } } }
		val stubborn =
			thread {
				runCatching {
					runs.run(9, 0, false, { true }, {}) {
						while (goOn.count > 0) Thread.onSpinWait()
						true
					}
				}
			}
		await { runs.running(9) != null && runs.running(7) != null }
		runs.stop(9)
		await { notices.isNotEmpty() }
		assertThat(app.isAlive).isTrue()
		goOn.countDown()
		stubborn.join(10_000)
		app.join(10_000)
		assertThat(notices.map { it.stuck to it.limitMs }).containsExactly(true to 0, false to 0).inOrder()
	}

	@Test
	fun thatItEndedIsToldLast() {
		repeat(10) { n ->
			val app =
				thread {
					runCatching {
						run(0) {
							// It can only be woken when it is about to be told of.
							val end = System.nanoTime() + 180_000_000
							while (System.nanoTime() < end || runs.running(7) == null) Thread.onSpinWait()
							Thread.sleep(60_000)
							true
						}
					}
				}
			await { runs.running(7) != null }
			runs.stop(7)
			app.join(10_000)
			assertThat(app.isAlive).isFalse()
			if (notices.isNotEmpty()) assertThat(notices.last().stuck).isFalse()
			Thread.sleep(50)
			assertThat(notices.map { it.stuck }).isAnyOf(emptyList<Boolean>(), listOf(true, false))
			notices.clear()
		}
	}

	@Test
	fun oneThatWasTurnedOffBeforeItBeganDoesNotRun() {
		wanted = false
		assertThrows(ConditionStoppedException::class.java) { run(0) { throw AssertionError("ran") } }
		assertThat(runs.running(7)).isNull()
	}

	@Test
	fun thePlaceIsTheAppsCodeThatTheConditionCalled() {
		fun frame(
			name: String,
			line: Int = 1,
		) = StackTraceElement(name, "f", "F.kt", line)
		val debugger = frame("org.appdevforall.sqlitedebugger.engine.NativeBridge")
		val waits = arrayOf(frame("java.lang.Thread", -2), frame("x.Names", 42), frame("io.requery.Db"), debugger, frame("x.Caller"))
		assertThat(ConditionRuns.placeOf(waits)).isEqualTo("Names.f(F.kt:42)")
		// Not what called the statement.
		assertThat(ConditionRuns.placeOf(arrayOf(debugger, frame("x.Caller")))).isNull()
		assertThat(ConditionRuns.placeOf(arrayOf(frame("x.Caller")))).isNull()
		assertThat(ConditionRuns.usesNetwork(waits)).isFalse()
		assertThat(ConditionRuns.usesNetwork(arrayOf(frame("libcore.io.Linux"), frame("java.net.SocketInputStream"), *waits))).isTrue()
	}
}
