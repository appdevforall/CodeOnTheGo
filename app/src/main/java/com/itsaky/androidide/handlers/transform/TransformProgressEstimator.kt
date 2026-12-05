package com.itsaky.androidide.handlers.transform

/** What the status line says about the time left (ADFA-7442). */
sealed interface TimeLeft {
	data object Hidden : TimeLeft

	data class Minutes(
		val minutes: Int,
	) : TimeLeft

	data object AlmostDone : TimeLeft
}

/** Time left from the transform rate over the last [windowMs] (ADFA-7442); rough, so whole minutes. Main thread only. */
class TransformProgressEstimator(
	private val windowMs: Long = 30_000L,
	private val hiddenForMs: Long = 30_000L,
) {
	private class Sample(
		val timeMs: Long,
		val count: Int,
	)

	private val samples = ArrayDeque<Sample>()
	private var firstSampleMs: Long? = null

	fun reset() {
		samples.clear()
		firstSampleMs = null
	}

	fun add(
		count: Int,
		nowMs: Long,
	) {
		if (firstSampleMs == null) firstSampleMs = nowMs
		samples.addLast(Sample(nowMs, count))
		// Keep one sample at or before the window's start: the rate is measured from it.
		while (samples.size > 1 && samples[1].timeMs <= nowMs - windowMs) {
			samples.removeFirst()
		}
	}

	fun elapsedMs(): Long {
		val first = firstSampleMs ?: return 0L
		return samples.last().timeMs - first
	}

	fun timeLeft(expectedTotal: Int?): TimeLeft {
		if (expectedTotal == null || expectedTotal <= 0 || samples.isEmpty()) return TimeLeft.Hidden
		if (elapsedMs() < hiddenForMs) return TimeLeft.Hidden
		val last = samples.last()
		if (last.count >= expectedTotal) return TimeLeft.AlmostDone
		val base = samples.first()
		val spanMs = last.timeMs - base.timeMs
		val done = last.count - base.count
		if (spanMs <= 0L || done <= 0) return TimeLeft.Hidden
		val leftMs = (expectedTotal - last.count).toDouble() * spanMs / done
		if (leftMs < MINUTE_MS) return TimeLeft.AlmostDone
		return TimeLeft.Minutes(Math.round(leftMs / MINUTE_MS).toInt())
	}

	private companion object {
		const val MINUTE_MS = 60_000.0
	}
}
