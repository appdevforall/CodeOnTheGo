package com.itsaky.androidide.tooling.impl.progress

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CompletableFuture

class TransformCountThrottleTest {
	private var now = 0L
	private val sent = mutableListOf<Int>()
	private val timers = mutableListOf<Pair<Long, Runnable>>()
	private val futures = mutableListOf<CompletableFuture<Unit>>()
	private val throttle =
		TransformCountThrottle(
			send = { sent += it },
			nowMs = { now },
			schedule = { delayMs, task ->
				timers += delayMs to task
				CompletableFuture<Unit>().also { futures += it }
			},
		)

	private fun finishAt(ms: Long) {
		now = ms
		throttle.onTransformFinished()
	}

	@Test
	fun `a burst inside the interval is held for the timer`() {
		repeat(1_000) { finishAt(0L) }
		assertThat(sent).containsExactly(1)
		assertThat(timers.single().first).isEqualTo(500L)
		now = 500L
		timers.single().second.run()
		assertThat(sent).containsExactly(1, 1_000).inOrder()
	}

	@Test
	fun `the timer waits only for the rest of the interval, and one at a time`() {
		finishAt(0L)
		finishAt(200L)
		finishAt(300L)
		assertThat(timers.map { it.first }).containsExactly(300L)
	}

	@Test
	fun `a finish after the interval is sent at once`() {
		finishAt(0L)
		finishAt(500L)
		assertThat(sent).containsExactly(1, 2).inOrder()
		assertThat(timers).isEmpty()
	}

	@Test
	fun `flush sends the held count, cancels the timer and stops later sends`() {
		finishAt(0L)
		finishAt(100L)
		throttle.flush()
		assertThat(sent).containsExactly(1, 2).inOrder()
		assertThat(futures.single().isCancelled).isTrue()
		timers.single().second.run()
		finishAt(10_000L)
		throttle.flush()
		assertThat(sent).containsExactly(1, 2).inOrder()
	}

	@Test
	fun `flush with nothing held sends nothing`() {
		throttle.flush()
		assertThat(sent).isEmpty()
	}
}
