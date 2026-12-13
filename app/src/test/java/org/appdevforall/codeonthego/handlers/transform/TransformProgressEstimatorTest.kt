package org.appdevforall.codeonthego.handlers.transform

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TransformProgressEstimatorTest {
	private val estimator = TransformProgressEstimator()

	private fun feed(
		from: Int,
		to: Int,
		countAt: (Int) -> Int,
	) {
		for (second in from..to) estimator.add(countAt(second), second * 1_000L)
	}

	@Test
	fun `hidden for the first 30 seconds`() {
		estimator.add(10, 0L)
		estimator.add(100, 29_999L)
		assertThat(estimator.timeLeft(1_000, 29_999L)).isEqualTo(TimeLeft.Hidden)
		estimator.add(101, 30_000L)
		assertThat(estimator.timeLeft(1_000, 30_000L)).isEqualTo(TimeLeft.Minutes(5))
	}

	@Test
	fun `a steady rate gives whole minutes, rounded`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(600, 60_000L)).isEqualTo(TimeLeft.Minutes(9))
		assertThat(estimator.timeLeft(149, 60_000L)).isEqualTo(TimeLeft.Minutes(1))
		assertThat(estimator.timeLeft(150, 60_000L)).isEqualTo(TimeLeft.Minutes(2))
	}

	@Test
	fun `after the rate changes only the last 30 seconds count`() {
		feed(1, 60) { it }
		feed(61, 100) { 60 + 4 * (it - 60) }
		// The whole run's average, 219 in 99 s, would give 6.
		assertThat(estimator.timeLeft(1_000, 100_000L)).isEqualTo(TimeLeft.Minutes(3))
	}

	@Test
	fun `never negative - under a minute or at or past the total is almost done`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(100, 60_000L)).isEqualTo(TimeLeft.AlmostDone)
		assertThat(estimator.timeLeft(60, 60_000L)).isEqualTo(TimeLeft.AlmostDone)
		assertThat(estimator.timeLeft(50, 60_000L)).isEqualTo(TimeLeft.AlmostDone)
	}

	@Test
	fun `a stalled count past the total is almost done`() {
		estimator.add(1_300, 0L)
		estimator.add(1_300, 40_000L)
		assertThat(estimator.timeLeft(1_277, 40_000L)).isEqualTo(TimeLeft.AlmostDone)
	}

	@Test
	fun `no total or no progress hides the estimate`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(null, 60_000L)).isEqualTo(TimeLeft.Hidden)
		assertThat(estimator.timeLeft(0, 60_000L)).isEqualTo(TimeLeft.Hidden)
		val stalled = TransformProgressEstimator()
		stalled.add(50, 0L)
		stalled.add(50, 40_000L)
		assertThat(stalled.timeLeft(100, 60_000L)).isEqualTo(TimeLeft.Hidden)
	}

	@Test
	fun `elapsed runs from the first sample and reset forgets it`() {
		estimator.add(1, 5_000L)
		estimator.add(2, 12_000L)
		assertThat(estimator.elapsedMs(12_000L)).isEqualTo(7_000L)
		estimator.reset()
		estimator.add(3, 100_000L)
		assertThat(estimator.elapsedMs(100_000L)).isEqualTo(0L)
		assertThat(estimator.timeLeft(1_000, 100_000L)).isEqualTo(TimeLeft.Hidden)
	}

	@Test
	fun `a stall does not produce an absurd time left`() {
		feed(1, 120) { 5 * it }
		estimator.add(601, 300_000L)
		assertThat(estimator.timeLeft(1_277, 300_000L)).isEqualTo(TimeLeft.Hidden)
		for (second in 301..310) estimator.add(601 + 5 * (second - 300), second * 1_000L)
		// 626 left at 5 per second.
		assertThat(estimator.timeLeft(1_277, 310_000L)).isEqualTo(TimeLeft.Minutes(2))
	}

	@Test
	fun `the time left rises during a stall, then hides`() {
		feed(1, 60) { 5 * it }
		assertThat(estimator.timeLeft(1_277, 60_000L)).isEqualTo(TimeLeft.Minutes(3))
		// The base at 45 s holds 225, so 75 done in 30 s.
		assertThat(estimator.timeLeft(1_277, 75_000L)).isEqualTo(TimeLeft.Minutes(7))
		assertThat(estimator.timeLeft(1_277, 95_000L)).isEqualTo(TimeLeft.Hidden)
	}

	@Test
	fun `elapsed keeps counting between samples`() {
		estimator.add(1, 1_000L)
		estimator.add(2, 5_000L)
		assertThat(estimator.elapsedMs(65_000L)).isEqualTo(64_000L)
	}

	@Test
	fun `an estimate over two hours is hidden`() {
		feed(1, 40) { it }
		assertThat(estimator.timeLeft(100_000, 40_000L)).isEqualTo(TimeLeft.Hidden)
	}
}
