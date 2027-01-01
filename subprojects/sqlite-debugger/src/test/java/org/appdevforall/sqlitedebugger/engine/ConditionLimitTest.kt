package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConditionLimitTest {
	private val interrupts = AtomicInteger()

	@Test
	fun whatEndsInTimeIsNotInterrupted() {
		val limit = ConditionLimit(150)
		assertThat(limit.run({ interrupts.incrementAndGet() }) { true }).isTrue()
		assertThat(limit.run({ interrupts.incrementAndGet() }) { false }).isFalse()
		val own = IllegalStateException("its own")
		assertThat(
			assertThrows(IllegalStateException::class.java) {
				limit.run({ interrupts.incrementAndGet() }) { throw own }
			},
		).isSameInstanceAs(own)
		// The next statement would get it.
		Thread.sleep(400)
		assertThat(interrupts.get()).isEqualTo(0)
	}

	@Test
	fun whatTakesTooLongIsInterruptedOnce() {
		val limit = ConditionLimit(50)
		val interrupted = CountDownLatch(1)
		for (fails in listOf(false, true)) {
			assertThrows(ConditionTooSlowException::class.java) {
				limit.run({
					interrupts.incrementAndGet()
					interrupted.countDown()
				}) {
					// An app's Java function goes on until it returns, by itself.
					check(interrupted.await(10, TimeUnit.SECONDS))
					Thread.sleep(100)
					if (fails) throw DebugEngineException(9, "interrupted")
					true
				}
			}
		}
		assertThat(interrupts.get()).isEqualTo(2)
	}
}
