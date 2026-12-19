package org.appdevforall.codeonthego.indexing.service

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Job
import org.appdevforall.codeonthego.indexing.service.IndexingState.Idle
import org.appdevforall.codeonthego.indexing.service.IndexingState.Indexing
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@RunWith(JUnit4::class)
class IndexingProgressTrackerWorkTest {
	private var now = 0L
	private val tracker = IndexingProgressTracker { now }

	private fun advanceSeconds(seconds: Long) {
		now += TimeUnit.SECONDS.toNanos(seconds)
	}

	private val indexing: Indexing get() = tracker.state.value as Indexing

	@Test
	fun `work totals add up across sources and percent starts at zero`() {
		val pass = tracker.openPass()

		pass.track("a", Job(), workTotal = 30)
		pass.track("b", Job(), workTotal = 70)

		assertThat(indexing.percent).isEqualTo(0)
		assertThat(indexing.secondsLeft).isNull()
	}

	@Test
	fun `percent is null when no source reports a work total`() {
		val pass = tracker.openPass()

		pass.track("a", Job())
		pass.track("b", Job(), workTotal = 0)

		assertThat(tracker.state.value).isEqualTo(Indexing(done = 0, total = 2))
	}

	@Test
	fun `reportWork advances the percent`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 50)
		pass.track("b", Job(), 50)

		advanceSeconds(1)
		pass.reportWork("a", 25)

		assertThat(indexing.percent).isEqualTo(25)
	}

	@Test
	fun `reportWork is absolute, monotonic per source and capped at the total`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 100)

		advanceSeconds(1)
		pass.reportWork("a", 60)
		advanceSeconds(1)
		pass.reportWork("a", 10)
		assertThat(indexing.percent).isEqualTo(60)

		advanceSeconds(1)
		pass.reportWork("a", 500)
		assertThat(indexing.percent).isEqualTo(99)
	}

	@Test
	fun `reportWork for an unknown or finished source is ignored`() {
		val pass = tracker.openPass()
		val a = Job()
		pass.track("a", a, 10)
		pass.track("b", Job(), 10)
		a.complete()

		advanceSeconds(1)
		pass.reportWork("a", 3)
		pass.reportWork("zzz", 5)

		// a did no work and left the total; counted, its report would show as 30%.
		assertThat(indexing.percent).isEqualTo(0)
	}

	@Test
	fun `completion keeps the work a job did and drops the rest from the total, whatever the outcome`() {
		val pass = tracker.openPass()
		val a = Job()
		val b = Job()
		val c = Job()
		pass.track("a", a, 10)
		pass.track("b", b, 10)
		pass.track("c", c, 10)

		advanceSeconds(1)
		pass.reportWork("a", 10)
		a.complete()
		assertThat(indexing.percent).isEqualTo(33)
		advanceSeconds(1)
		pass.reportWork("b", 5)
		b.cancel()
		// done 15 of 25: b's undone half left the total.
		assertThat(indexing.percent).isEqualTo(60)
		c.completeExceptionally(RuntimeException("failed"))
		assertThat(indexing.percent).isEqualTo(99)
		pass.close()

		assertThat(tracker.state.value).isEqualTo(Idle)
	}

	@Test
	fun `a job that ends without doing its work does not count as work done`() {
		// A resubmit that finds its JAR already indexed skips and completes at once. Credited whole,
		// its work read as a burst: the percent jumped and the rate spiked (ADFA-7443, F04).
		val pass = tracker.openPass()
		val a = Job()
		val skipped = Job()
		pass.track("a", a, 1_000)
		pass.track("skipped", skipped, 1_000)
		for (second in 1..20) {
			advanceSeconds(1)
			pass.reportWork("a", second * 10)
		}

		skipped.complete()
		assertThat(indexing.percent).isEqualTo(20)

		for (second in 21..25) {
			advanceSeconds(1)
			pass.reportWork("a", second * 10)
		}
		// 750 classes left at 10 a second.
		assertThat(indexing.secondsLeft!!.toDouble()).isWithin(75 * 0.15).of(75.0)
	}

	@Test
	fun `an import's rows weigh one symbol each and leave the average for unmeasured sources alone`() {
		val pass = tracker.openPass()
		pass.track("scan", Job(), 100)
		pass.track("unmeasured", Job(), 100)
		pass.track("import", Job(), 1_000, symbolsPerUnit = 1.0)
		advanceSeconds(1)
		pass.reportWork("scan", 10, 40)
		advanceSeconds(1)
		pass.reportWork("import", 560, 560)

		// Of scan 400 + unmeasured 100 x 4 (the scan's ratio, not the import's) + import 1,000, 600 done.
		assertThat(indexing.percent).isEqualTo(33)
	}

	@Test
	fun `a superseding job replaces the work total and resets its done`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 100)
		pass.track("b", Job(), 100)
		advanceSeconds(1)
		pass.reportWork("a", 100)
		assertThat(indexing.percent).isEqualTo(50)

		pass.track("a", Job(), 200)
		advanceSeconds(1)
		pass.reportWork("a", 50)

		// done 50 of 300 now, but the percent holds at 50 until it is caught up.
		assertThat(indexing.percent).isEqualTo(50)
		advanceSeconds(1)
		pass.reportWork("a", 200)
		assertThat(indexing.percent).isEqualTo(66)
	}

	@Test
	fun `tracking the job already pending for a source keeps its progress`() {
		// BackgroundIndexer folds a resubmit into the running job and returns it, and the service
		// tracks it again (seen on the J7 with android.jar, ADFA-7443).
		val pass = tracker.openPass()
		val job = Job()
		pass.track("a", job, 100)
		pass.track("b", Job(), 100)
		advanceSeconds(1)
		pass.reportWork("a", 10, 200)
		advanceSeconds(1)
		pass.reportWork("b", 90, 360)
		// a weighs 20 symbols per class, b 4: done 560 of 2,400.
		assertThat(indexing.percent).isEqualTo(23)

		tracker.openPass().track("a", job, 100)

		// Losing a's progress would weigh it at b's 4 per class: done 360 of 800, 45%.
		assertThat(indexing.total).isEqualTo(2)
		assertThat(indexing.percent).isEqualTo(23)
	}

	@Test
	fun `a superseded job's reports do not count toward its replacement`() {
		val pass = tracker.openPass()
		val old = Job()
		pass.track("a", old, 100)
		pass.track("b", Job(), 100)
		advanceSeconds(1)
		pass.reportWork("a", 90, job = old)
		assertThat(indexing.percent).isEqualTo(45)

		val replacement = Job()
		pass.track("a", replacement, 100)
		advanceSeconds(1)
		// The old job's scan reports once more before its cancellation is seen.
		pass.reportWork("a", 91, job = old)
		advanceSeconds(1)
		pass.reportWork("a", 10, job = replacement)
		advanceSeconds(1)
		pass.reportWork("b", 80, job = null)

		// a 10 + b 80 of 200; the percent held at 45 until real progress passes it.
		advanceSeconds(1)
		pass.reportWork("a", 20, job = replacement)
		assertThat(indexing.percent).isEqualTo(50)
	}

	@Test
	fun `drifting symbols per class keep the time left within its limits`() {
		// One big source whose classes come in runs of 10 and 30 symbols each, so its measured
		// symbols per class, and with it the total, swing on nearly every publish without the set
		// of sources changing.
		val pass = tracker.openPass()
		val job = Job()
		pass.track("android.jar", job, 10_000)
		var previous: Long? = null
		var lastNanos = now
		var symbols = 0
		// One tick a second, so every tick publishes and the limits apply from tick to tick.
		for (tick in 1..150) {
			now += TimeUnit.SECONDS.toNanos(1)
			val classes = tick * 40
			symbols += 40 * if ((tick / 10) % 2 == 0) 10 else 30
			pass.reportWork("android.jar", classes, symbols, job)
			val shown = indexing.secondsLeft ?: continue
			val seconds = (now - lastNanos) / 1e9
			if (previous != null && seconds > 0) {
				val step = maxOf(5.0, previous / 10.0) * seconds / 5 + 1
				assertThat(shown.toDouble()).isAtMost(previous + step)
				assertThat(shown.toDouble()).isAtLeast(previous - seconds - step)
			}
			previous = shown
			lastNanos = now
		}
		assertThat(previous).isNotNull()
	}

	@Test
	fun `small sources measured for the first time after the warm-up keep the time left within its limits`() {
		// Hundreds of small JARs get their turn at the index lock one after another, so their first
		// ratios arrive over tens of seconds, each measured slightly off the running average.
		val pass = tracker.openPass()
		val big = Job()
		pass.track("android.jar", big, 5_000)
		val small = (1..300).map { "lib$it.jar" to Job() }
		for ((id, job) in small) pass.track(id, job, 40)
		var previous: Long? = null
		var lastNanos = now
		var bigClasses = 0
		// One tick a second: android.jar's report publishes, and the six small JARs measured in
		// the same tick are counted at the next.
		for (tick in 1..60) {
			now += TimeUnit.SECONDS.toNanos(1)
			bigClasses += 20
			pass.reportWork("android.jar", bigClasses, bigClasses * 20, big)
			if (tick in 11..60) {
				for (k in 0 until 6) {
					val (id, job) = small[(tick - 11) * 6 + k]
					pass.reportWork(id, 1, if (k % 2 == 0) 3 else 6, job)
				}
			}
			val shown = indexing.secondsLeft ?: continue
			val seconds = (now - lastNanos) / 1e9
			if (previous != null && seconds > 0) {
				val step = maxOf(5.0, previous / 10.0) * seconds / 5 + 1
				assertThat(shown.toDouble()).isAtMost(previous + step)
				assertThat(shown.toDouble()).isAtLeast(previous - seconds - step)
			}
			previous = shown
			lastNanos = now
		}
		assertThat(previous).isNotNull()
	}

	@Test
	fun `a job that finishes while the pass is still submitting does not latch the percent`() {
		val pass = tracker.openPass()

		pass.submitting {
			val tiny = Job()
			pass.track("tiny.jar", tiny, 1)
			tiny.complete()
			pass.track("big.jar", Job(), 999)
		}

		// 1 of 1,000 done; published at once, the completion would have read 99%.
		assertThat(indexing.percent).isEqualTo(0)
		assertThat(indexing.done).isEqualTo(1)
		assertThat(indexing.total).isEqualTo(2)
	}

	@Test
	fun `nothing is published while submitting, and once afterwards`() {
		val pass = tracker.openPass()
		val seen = mutableListOf<IndexingState>()

		pass.submitting {
			pass.track("a.jar", Job(), 10)
			seen += tracker.state.value
		}

		assertThat(seen).containsExactly(Idle)
		assertThat(indexing.total).isEqualTo(1)
	}

	@Test
	fun `a first measurement that moves the total through the average lifts the limits`() {
		// a (1 symbol per class) runs; b (10,000 classes) hasn't started, so it takes the average.
		// c is one class of 100 symbols: its own weight moves the total by 0.5%, but measuring it
		// lifts the average to about 1.5, so b's share grows by half and the whole total by about a
		// quarter.
		val pass = tracker.openPass()
		val a = Job()
		val c = Job()
		pass.track("a", a, 10_000)
		pass.track("b", Job(), 10_000)
		pass.track("c", c, 1)
		var previous: Long? = null
		for (tick in 1..20) {
			now += TimeUnit.SECONDS.toNanos(1)
			pass.reportWork("a", tick * 10, tick * 10, a)
			previous = indexing.secondsLeft ?: previous
		}
		now += TimeUnit.SECONDS.toNanos(1)
		pass.reportWork("c", 1, 100, c)

		// The limits would allow 2% in a second; the new estimate (about 13% higher, as c's symbols
		// also raise the measured rate) is taken at once.
		assertThat(previous).isNotNull()
		assertThat(indexing.secondsLeft!!.toDouble()).isGreaterThan(previous!! * 1.08)
	}

	@Test
	fun `percent never decreases when a jar is added mid-pass`() {
		val pass = tracker.openPass()
		val a = Job()
		pass.track("a", a, 100)
		advanceSeconds(1)
		pass.reportWork("a", 80)
		assertThat(indexing.percent).isEqualTo(80)

		pass.track("b", Job(), 400)
		assertThat(indexing.percent).isEqualTo(80)

		advanceSeconds(1)
		pass.reportWork("b", 350)
		assertThat(indexing.percent).isEqualTo(86)
	}

	@Test
	fun `work is reported for pending sources after their pass closed`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 100)
		pass.close()

		advanceSeconds(1)
		pass.reportWork("a", 40)

		assertThat(indexing.percent).isEqualTo(40)
	}

	@Test
	fun `going idle resets the work and the percent`() {
		val pass = tracker.openPass()
		val a = Job()
		pass.track("a", a, 100)
		advanceSeconds(1)
		pass.reportWork("a", 90)
		a.complete()
		pass.close()
		assertThat(tracker.state.value).isEqualTo(Idle)

		tracker.openPass().track("b", Job(), 100)

		assertThat(indexing.percent).isEqualTo(0)
		assertThat(indexing.done).isEqualTo(0)
	}

	@Test
	fun `reportWork publishes at most once per second`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 1000)

		advanceSeconds(1)
		pass.reportWork("a", 100)
		assertThat(indexing.percent).isEqualTo(10)

		now += TimeUnit.MILLISECONDS.toNanos(400)
		pass.reportWork("a", 200)
		assertThat(indexing.percent).isEqualTo(10)

		now += TimeUnit.MILLISECONDS.toNanos(700)
		pass.reportWork("a", 300)
		assertThat(indexing.percent).isEqualTo(30)
	}

	@Test
	fun `completion publishes immediately even inside the throttle interval`() {
		val pass = tracker.openPass()
		val a = Job()
		pass.track("a", a, 100)
		pass.track("b", Job(), 100)
		advanceSeconds(1)
		pass.reportWork("a", 10)
		pass.reportWork("a", 100)
		assertThat(indexing.percent).isEqualTo(5)

		a.complete()

		assertThat(indexing.done).isEqualTo(1)
		assertThat(indexing.percent).isEqualTo(50)
	}

	@Test
	fun `an estimate appears after the warm-up while work progresses`() {
		val pass = tracker.openPass()
		pass.track("a", Job(), 1000)
		for (second in 1..20) {
			advanceSeconds(1)
			pass.reportWork("a", second * 10)
		}

		assertThat(indexing.secondsLeft).isNotNull()
		assertThat(indexing.secondsLeft!!).isIn(
			com.google.common.collect.Range
				.closed(75L, 85L),
		)
	}

	/*
	 * ADFA-7443's J7 shape through the tracker: 59 small sources (4 symbols per class file, 56,636
	 * symbols) and android.jar (4,800 class files, 96,143 symbols) share one lock-bound writer.
	 * While the small ones run it writes about 930 symbols/s, android.jar getting 8,000 of them
	 * in the first 60 s; alone, android.jar writes 800/s.
	 */
	@Test
	fun `J7 shape - the estimate tracks the true remaining time`() {
		val pass = tracker.openPass()
		val smallSymbols = DoubleArray(59) { i -> if (i == 58) 12_000.0 else (56_636.0 - 12_000.0) / 58 * (0.2 + 1.6 * i / 57) }
		smallSymbols.indices.forEach { smallSymbols[it] *= 56_636.0 / smallSymbols.sum() }
		val smallClasses = smallSymbols.map { (it / 4).toInt() }
		val smallJobs = smallSymbols.indices.map { Job() }
		smallSymbols.indices.forEach { pass.track("s$it", smallJobs[it], smallClasses[it]) }
		val androidJob = Job()
		pass.track("android", androidJob, 4_800)

		val smallDone = DoubleArray(59)
		var androidDone = 0.0
		val estimates = mutableMapOf<Int, Long?>()
		var finishedAt = 0
		for (second in 1..400) {
			advanceSeconds(1)
			val active = smallSymbols.indices.filter { smallDone[it] < smallSymbols[it] }
			var budget = 930.0
			if (active.isNotEmpty()) {
				val androidShare = 8_000.0 / 60
				androidDone += androidShare
				budget -= androidShare
				// Water-filling: equal shares, a source that needs less gives the rest back.
				var left = active.sortedBy { smallSymbols[it] - smallDone[it] }
				while (left.isNotEmpty() && budget > 1e-9) {
					val share = budget / left.size
					val first = left.first()
					val give = minOf(share, smallSymbols[first] - smallDone[first])
					smallDone[first] += give
					budget -= give
					left = left.drop(1)
				}
			} else {
				androidDone += 800.0
			}
			androidDone = minOf(androidDone, 96_143.0)
			smallSymbols.indices.forEach { i ->
				val classes = (smallDone[i] / 4).toInt()
				pass.reportWork("s$i", classes, smallDone[i].toInt())
				if (smallDone[i] >= smallSymbols[i] && !smallJobs[i].isCompleted) smallJobs[i].complete()
			}
			pass.reportWork("android", (androidDone * 4_800 / 96_143).toInt(), androidDone.toInt())
			if (androidDone >= 96_143.0) {
				finishedAt = second
				break
			}
			estimates[second] = (tracker.state.value as Indexing).secondsLeft
		}

		assertThat(finishedAt).isGreaterThan(150)
		for (second in 1..9) assertThat(estimates[second]).isNull()
		assertThat(estimates[15]).isNotNull()
		for (second in listOf(60, 120)) {
			val trueRemaining = (finishedAt - second).toDouble()
			val estimate = estimates.getValue(second)!!
			assertThat(abs(estimate - trueRemaining) / trueRemaining).isLessThan(0.35)
		}
	}
}
