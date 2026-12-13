package org.appdevforall.codeonthego.handlers.transform

/** What the status line says about the time left (ADFA-7442). */
sealed interface TimeLeft {
	data object Hidden : TimeLeft

	data class Minutes(
		val minutes: Int,
	) : TimeLeft

	data object AlmostDone : TimeLeft
}

/**
 * Time left from the transforms finished in the last [windowMs], measured up to now: a stall raises the estimate, then
 * hides it (ADFA-7442). Whole minutes. Main thread only.
 */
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
		while (samples.size > 1 && samples.first().timeMs < nowMs - windowMs) {
			samples.removeFirst()
		}
	}

	fun elapsedMs(nowMs: Long): Long {
		val first = firstSampleMs ?: return 0L
		return (nowMs - first).coerceAtLeast(0L)
	}

	fun timeLeft(
		expectedTotal: Int?,
		nowMs: Long,
	): TimeLeft {
		if (expectedTotal == null || expectedTotal <= 0 || samples.isEmpty()) return TimeLeft.Hidden
		if (elapsedMs(nowMs) < hiddenForMs) return TimeLeft.Hidden
		val last = samples.last()
		if (last.count >= expectedTotal) return TimeLeft.AlmostDone
		val base = samples.firstOrNull { it.timeMs >= nowMs - windowMs } ?: return TimeLeft.Hidden
		val done = last.count - base.count
		val spanMs = nowMs - base.timeMs
		if (done <= 0 || spanMs < MIN_SPAN_MS) return TimeLeft.Hidden
		val leftMs = (expectedTotal - last.count).toDouble() * spanMs / done
		if (leftMs < MINUTE_MS) return TimeLeft.AlmostDone
		if (leftMs > MAX_SHOWN_MS) return TimeLeft.Hidden
		return TimeLeft.Minutes(Math.round(leftMs / MINUTE_MS).toInt())
	}

	private companion object {
		const val MINUTE_MS = 60_000.0
		const val MIN_SPAN_MS = 5_000L

		// Beyond two hours the rate is too uncertain to show.
		const val MAX_SHOWN_MS = 120 * 60_000L
	}
}
