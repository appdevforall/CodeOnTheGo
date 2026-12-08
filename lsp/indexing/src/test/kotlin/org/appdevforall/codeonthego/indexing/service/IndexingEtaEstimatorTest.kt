package org.appdevforall.codeonthego.indexing.service

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@RunWith(JUnit4::class)
class IndexingEtaEstimatorTest {
	private var now = 0L
	private val estimator = IndexingEtaEstimator { now }

	private fun at(
		seconds: Double,
		done: Int,
		total: Int,
		modelChanged: Boolean = false,
	): IndexingEtaEstimator.Estimate {
		now = (seconds * TimeUnit.SECONDS.toNanos(1)).toLong()
		return estimator.update(done, total, modelChanged)
	}

	@Test
	fun `no estimate before ten seconds even with a steady rate`() {
		for (s in 0..9) {
			val estimate = at(s.toDouble(), s * 10, 1000)
			assertThat(estimate.secondsLeft).isNull()
		}
		assertThat(at(10.0, 100, 1000).secondsLeft).isNotNull()
	}

	@Test
	fun `steady rate gives the exact remaining time`() {
		var last: IndexingEtaEstimator.Estimate? = null
		for (s in 0..30) last = at(s.toDouble(), s * 10, 1000)

		assertThat(last!!.secondsLeft).isEqualTo(70)
	}

	@Test
	fun `percent is floored, below 100 and never decreases when the total grows`() {
		assertThat(at(0.0, 0, 100).percent).isEqualTo(0)
		assertThat(at(1.0, 99, 100).percent).isEqualTo(99)
		assertThat(at(2.0, 100, 100).percent).isEqualTo(99)
		assertThat(at(3.0, 100, 1000).percent).isEqualTo(99)
		assertThat(at(4.0, 500, 1000).percent).isEqualTo(99)
		assertThat(at(5.0, 33, 100).percent).isEqualTo(99)
	}

	@Test
	fun `percent is null while no work total is known`() {
		assertThat(at(0.0, 0, 0)).isEqualTo(IndexingEtaEstimator.Estimate(null, null))
	}

	/** The most the display may move from a countdown in [seconds] of real time, plus 1 s of rounding. */
	private fun band(
		previous: Long,
		seconds: Double,
	): Double = maxOf(5.0, previous / 10.0) * seconds / 5 + 1

	@Test
	fun `the displayed time may rise only 10 percent or 5 seconds per 5 seconds of real time`() {
		for (s in 0..20) at(s.toDouble(), s * 10, 10_000)
		val before = at(21.0, 210, 10_000).secondsLeft!!

		// The rate collapses; the raw estimate soars but the display climbs slowly, however often
		// it is updated.
		var previous = before
		var t = 21.0
		while (t < 40.0) {
			t += 0.25
			val shown = at(t, 210, 10_000).secondsLeft!!
			assertThat(shown.toDouble()).isAtMost(previous + band(previous, 0.25))
			previous = shown
		}
		// The limit compounds continuously, so 19 s allow e^(0.1 * 19 / 5), about 1.46 times, the
		// same at any update rate (one per second allows 1.02^19).
		assertThat(previous.toDouble()).isAtMost(before * Math.exp(0.1 * 19 / 5) + 4)
	}

	@Test
	fun `the displayed time may fall only by the time passed plus 10 percent or 5 seconds per 5 seconds`() {
		for (s in 0..30) at(s.toDouble(), s * 10, 10_000)
		var previous = at(31.0, 310, 10_000).secondsLeft!!

		// A burst: work done leaps, so the raw estimate collapses for a whole window.
		for (s in 32..40) {
			val shown = at(s.toDouble(), 310 + (s - 31) * 600, 10_000).secondsLeft!!
			assertThat(shown.toDouble()).isAtLeast(previous - 1 - band(previous, 1.0))
			previous = shown
		}
	}

	@Test
	fun `the displayed time may jump when the work model changed`() {
		for (s in 0..20) at(s.toDouble(), s * 10, 1000)
		val before = at(21.0, 210, 1000).secondsLeft!!

		val after = at(22.0, 220, 100_000, modelChanged = true).secondsLeft!!

		assertThat(after).isGreaterThan(before * 2)
	}

	@Test
	fun `a total that grows without a model change does not lift the limit`() {
		for (s in 0..20) at(s.toDouble(), s * 10, 1000)
		val before = at(21.0, 210, 1000).secondsLeft!!

		val after = at(22.0, 220, 100_000).secondsLeft!!

		assertThat(after.toDouble()).isAtMost(before + band(before, 1.0))
	}

	@Test
	fun `a total that jitters does not lift the limit`() {
		// The total drifts up and down a few percent per update, as measured weights settle.
		for (s in 0..20) at(s.toDouble(), s * 10, 10_000)
		var previous = at(21.0, 210, 10_000).secondsLeft!!
		for (s in 22..60) {
			val total = if (s % 2 == 0) 10_600 else 9_400
			val shown = at(s.toDouble(), s * 10, total).secondsLeft!!
			assertThat(shown.toDouble()).isAtMost(previous + band(previous, 1.0))
			assertThat(shown.toDouble()).isAtLeast(previous - 1 - band(previous, 1.0))
			previous = shown
		}
	}

	@Test
	fun `a time left of a day or more is withheld`() {
		for (s in 0..20) at(s.toDouble(), s, Int.MAX_VALUE)

		val atCap = at(21.0, 21, Int.MAX_VALUE, modelChanged = true)
		assertThat(atCap.secondsLeft).isNull()
		assertThat(atCap.percent).isEqualTo(0)
		// Below the cap again (the work model changed), the time shows.
		assertThat(at(22.0, 22, 1_000, modelChanged = true).secondsLeft).isNotNull()
	}

	@Test
	fun `reset starts a new pass with a new warm-up`() {
		for (s in 0..20) at(s.toDouble(), s * 10, 1000)
		estimator.reset()

		assertThat(at(30.0, 0, 500).secondsLeft).isNull()
		assertThat(at(31.0, 5, 500).secondsLeft).isNull()
		assertThat(at(30.0 + 11, 100, 500).secondsLeft).isNotNull()
	}

	@Test
	fun `after the cap the next estimate is taken raw, not eased down from a day`() {
		// A slow first window (the index lock contended) puts the estimate at the cap; then the
		// rate picks up without any change of shape.
		for (s in 0..10) at(s.toDouble(), s * 2, 300_000)
		assertThat(at(11.0, 22, 300_000).secondsLeft).isNull()

		var done = 22
		var shown: Long? = null
		for (s in 12..30) {
			done += 1_000
			shown = at(s.toDouble(), done, 300_000).secondsLeft ?: continue
			assertThat(shown).isLessThan(23 * 60 * 60L)
		}
		assertThat(shown).isNotNull()
	}

	/*
	 * The J7 shape from ADFA-7443, in symbols (the unit the tracker feeds): the 59 small sources
	 * write 56,636 by 61 s while android.jar (96,143) writes about 8,000 in the first 60 s, then 800
	 * per second alone until 168 s.
	 */
	private fun j7Done(seconds: Double): Int {
		val others = OTHERS_SYMBOLS * (seconds / 61).coerceAtMost(1.0)
		val android =
			if (seconds <= 60) {
				ANDROID_EARLY_SYMBOLS * seconds / 60
			} else {
				(ANDROID_EARLY_SYMBOLS + (seconds - 60) * ANDROID_ALONE_RATE).coerceAtMost(ANDROID_SYMBOLS)
			}
		return (others + android).toInt()
	}

	private fun j7Replay(upTo: Int): Map<Int, IndexingEtaEstimator.Estimate> {
		val total = (OTHERS_SYMBOLS + ANDROID_SYMBOLS).toInt()
		val out = mutableMapOf<Int, IndexingEtaEstimator.Estimate>()
		for (s in 0..upTo) out[s] = at(s.toDouble(), j7Done(s.toDouble()), total)
		return out
	}

	@Test
	fun `J7 shape - nothing before 10 s, a finite estimate at 15 s`() {
		val shown = j7Replay(15)

		for (s in 0..9) assertThat(shown.getValue(s).secondsLeft).isNull()
		val at15 = shown.getValue(15).secondsLeft
		assertThat(at15).isNotNull()
		assertThat(at15!!).isGreaterThan(0L)
		assertThat(at15).isLessThan(100_000L)
	}

	@Test
	fun `J7 shape - the estimate is within 35 percent of the true remaining time at 60 s and 120 s`() {
		val shown = j7Replay(120)

		for ((second, trueRemaining) in listOf(60 to 110L, 120 to 50L)) {
			val estimate = shown.getValue(second).secondsLeft!!
			val error = abs(estimate - trueRemaining).toDouble() / trueRemaining
			assertThat(error).isLessThan(0.35)
		}
	}

	@Test
	fun `J7 shape - the display never rises beyond the allowed step without total growth`() {
		val shown = j7Replay(160)

		var previous: Long? = null
		for (s in 0..160) {
			val seconds = shown.getValue(s).secondsLeft ?: continue
			if (previous != null) assertThat(seconds.toDouble()).isAtMost(previous + band(previous, 1.0))
			previous = seconds
		}
	}

	private companion object {
		const val ANDROID_SYMBOLS = 96_143.0
		const val ANDROID_EARLY_SYMBOLS = 8_000.0
		const val ANDROID_ALONE_RATE = 800.0
		const val OTHERS_SYMBOLS = 56_636.0
	}
}
