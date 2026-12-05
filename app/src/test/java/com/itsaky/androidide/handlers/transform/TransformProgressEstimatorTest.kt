package com.itsaky.androidide.handlers.transform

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
		assertThat(estimator.timeLeft(1_000)).isEqualTo(TimeLeft.Hidden)
		estimator.add(101, 30_000L)
		assertThat(estimator.timeLeft(1_000)).isEqualTo(TimeLeft.Minutes(5))
	}

	@Test
	fun `a steady rate gives whole minutes, rounded`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(600)).isEqualTo(TimeLeft.Minutes(9))
		assertThat(estimator.timeLeft(149)).isEqualTo(TimeLeft.Minutes(1))
		assertThat(estimator.timeLeft(150)).isEqualTo(TimeLeft.Minutes(2))
	}

	@Test
	fun `after the rate changes only the last 30 seconds count`() {
		feed(1, 60) { it }
		feed(61, 100) { 60 + 4 * (it - 60) }
		// The whole run's average, 219 in 99 s, would give 6.
		assertThat(estimator.timeLeft(1_000)).isEqualTo(TimeLeft.Minutes(3))
	}

	@Test
	fun `never negative - under a minute or at or past the total is almost done`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(100)).isEqualTo(TimeLeft.AlmostDone)
		assertThat(estimator.timeLeft(60)).isEqualTo(TimeLeft.AlmostDone)
		assertThat(estimator.timeLeft(50)).isEqualTo(TimeLeft.AlmostDone)
	}

	@Test
	fun `a stalled count past the total is almost done`() {
		estimator.add(1_300, 0L)
		estimator.add(1_300, 40_000L)
		assertThat(estimator.timeLeft(1_277)).isEqualTo(TimeLeft.AlmostDone)
	}

	@Test
	fun `no total or no progress hides the estimate`() {
		feed(1, 60) { it }
		assertThat(estimator.timeLeft(null)).isEqualTo(TimeLeft.Hidden)
		assertThat(estimator.timeLeft(0)).isEqualTo(TimeLeft.Hidden)
		val stalled = TransformProgressEstimator()
		stalled.add(50, 0L)
		stalled.add(50, 40_000L)
		assertThat(stalled.timeLeft(100)).isEqualTo(TimeLeft.Hidden)
	}

	@Test
	fun `elapsed runs from the first sample and reset forgets it`() {
		estimator.add(1, 5_000L)
		estimator.add(2, 12_000L)
		assertThat(estimator.elapsedMs()).isEqualTo(7_000L)
		estimator.reset()
		estimator.add(3, 100_000L)
		assertThat(estimator.elapsedMs()).isEqualTo(0L)
		assertThat(estimator.timeLeft(1_000)).isEqualTo(TimeLeft.Hidden)
	}
}
