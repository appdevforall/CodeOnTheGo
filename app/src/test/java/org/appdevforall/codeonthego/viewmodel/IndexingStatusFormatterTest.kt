package org.appdevforall.codeonthego.viewmodel

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.indexing.service.IndexingEtaEstimator
import org.appdevforall.codeonthego.indexing.service.IndexingState
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.TimeUnit

@RunWith(JUnit4::class)
class IndexingStatusFormatterTest {
	private fun format(state: IndexingState.Indexing): String =
		IndexingStatusFormatter.format(
			state,
			jarCounts = { done, total -> "Indexing classes ($done/$total)" },
			percent = { pct -> "Indexing classes: $pct%" },
			percentWithEta = { pct, left -> "Indexing classes: $pct%, $left" },
			lessThanMinute = { "less than a minute left" },
			minutesLeft = { min -> "about $min min left" },
		)

	private fun withSeconds(seconds: Long?) = IndexingState.Indexing(3, 10, percent = 40, secondsLeft = seconds)

	@Test
	fun `without a percent the jar counts are shown`() {
		assertThat(format(IndexingState.Indexing(3, 10))).isEqualTo("Indexing classes (3/10)")
	}

	@Test
	fun `a percent without an estimate shows only the percent`() {
		assertThat(format(withSeconds(null))).isEqualTo("Indexing classes: 40%")
	}

	@Test
	fun `under a minute reads less than a minute`() {
		assertThat(format(withSeconds(0))).isEqualTo("Indexing classes: 40%, less than a minute left")
		assertThat(format(withSeconds(59))).isEqualTo("Indexing classes: 40%, less than a minute left")
	}

	@Test
	fun `minutes round half up`() {
		assertThat(format(withSeconds(60))).endsWith("about 1 min left")
		assertThat(format(withSeconds(89))).endsWith("about 1 min left")
		assertThat(format(withSeconds(90))).endsWith("about 2 min left")
		assertThat(format(withSeconds(149))).endsWith("about 2 min left")
		assertThat(format(withSeconds(150))).endsWith("about 3 min left")
	}

	@Test
	fun `the text does not flicker while the work progresses at a jittery rate`() {
		var now = 0L
		val estimator = IndexingEtaEstimator { now }
		val total = 10_000
		var done = 0
		val texts = mutableListOf<String>()
		for (second in 1..150) {
			now = TimeUnit.SECONDS.toNanos(second.toLong())
			// A steady 40 per second with up to +-30% jitter.
			done += 40 + (if (second % 2 == 0) 12 else -12) + (second % 5 - 2) * 2
			val estimate = estimator.update(done, total)
			// The percent moves every few seconds by design; hold it to see the time-left part alone.
			texts += format(IndexingState.Indexing(0, 1, 40, estimate.secondsLeft))
		}

		val shown = texts.filter { it.contains("min left") || it.contains("less than") }
		val changes = shown.zipWithNext().count { (a, b) -> a != b }
		assertThat(shown).isNotEmpty()
		// 250 s of work left at the start: 4 min down to under 1; no value comes back once left.
		assertThat(changes).isAtMost(6)
		assertThat(shown.distinct().size).isEqualTo(changes + 1)
	}
}
