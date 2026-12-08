package org.appdevforall.codeonthego.indexing.service

import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max

/**
 * Turns samples of overall indexing work into a never-decreasing percentage and a time-left
 * estimate that does not jump around.
 *
 * The time left is the work still to do divided by the combined rate over the last [WINDOW_NANOS],
 * smoothed over time. It is withheld until [WARMUP_NANOS] after the first sample, and until the
 * window spans at least [MIN_SPAN_NANOS]. Between updates the displayed seconds may rise above the
 * previous value by at most a step, and fall by at most the time that passed plus a step, where a
 * step is 10% of the previous value or [MIN_STEP_SECONDS], whichever is larger, per [STEP_NANOS] of
 * real time. So a stall holds the display rather than counting it down, and an estimate that
 * started too low can still climb. The limits are lifted when the caller says the work model
 * changed shape (a source added or replaced, or a source's weight first measured); drift in the
 * total as measured weights settle does not lift them. They are per unit of time, not per update,
 * so frequent updates cannot add up to a jump. The time left is capped at [MAX_SECONDS], and
 * withheld while at the cap.
 *
 * Nothing here assumes a rate; one lock serializes the index writes, so only the combined rate is
 * meaningful, and it is measured live.
 *
 * The unit of work is whatever the caller feeds; [IndexingProgressTracker] feeds symbols, estimated
 * for work not yet done from the symbols per class file each source has shown, since the writes
 * cost per symbol.
 *
 * Not thread-safe; [IndexingProgressTracker] calls it under its lock. Call [reset] when indexing
 * goes idle.
 *
 * @param clock a monotonic clock in nanoseconds.
 */
class IndexingEtaEstimator(
	private val clock: () -> Long = System::nanoTime,
) {
	/**
	 * What to show: [percent] is null while no work total is known, [secondsLeft] is null until the
	 * warm-up passes and a rate can be measured.
	 */
	data class Estimate(
		val percent: Int?,
		val secondsLeft: Long?,
	)

	private class Sample(
		val nanos: Long,
		val workDone: Int,
	)

	private val samples = ArrayDeque<Sample>()
	private var startNanos: Long? = null
	private var lastPercent = 0
	private var lastSeconds: Double? = null
	private var lastSecondsNanos = 0L
	private var smoothedRate: Double? = null
	private var lastRateNanos = 0L

	/**
	 * Records that [workDone] of [workTotal] is finished now and returns what to display.
	 * [modelChanged] lets the displayed time jump to the new estimate at once.
	 */
	fun update(
		workDone: Int,
		workTotal: Int,
		modelChanged: Boolean = false,
	): Estimate {
		val now = clock()
		val start = startNanos ?: now.also { startNanos = it }
		if (workTotal <= 0) return Estimate(null, null)

		// Work done fell (a source was superseded): the old samples no longer describe the rate.
		if (samples.lastOrNull()?.let { workDone < it.workDone } == true) samples.clear()
		samples += Sample(now, workDone)
		while (samples.first().nanos < now - WINDOW_NANOS) samples.removeFirst()

		val raw = (100L * workDone / workTotal).toInt().coerceIn(0, 99)
		lastPercent = max(lastPercent, raw)

		measureRate(now, workDone)
		val secondsLeft = secondsLeft(now, now - start, workDone, workTotal, modelChanged)
		return Estimate(lastPercent, secondsLeft)
	}

	/** Forgets everything; the next [update] starts a new pass. */
	fun reset() {
		samples.clear()
		startNanos = null
		lastPercent = 0
		lastSeconds = null
		lastSecondsNanos = 0L
		smoothedRate = null
		lastRateNanos = 0L
	}

	private fun measureRate(
		now: Long,
		workDone: Int,
	) {
		val oldest = samples.first()
		val span = now - oldest.nanos
		if (span < MIN_SPAN_NANOS) return
		val windowRate = (workDone - oldest.workDone).toDouble() / (span.toDouble() / NANOS_PER_SECOND)
		val previous = smoothedRate
		val dt = now - lastRateNanos
		smoothedRate =
			when {
				previous == null -> {
					windowRate
				}

				dt <= 0 -> {
					previous
				}

				else -> {
					val alpha = 1.0 - exp(-dt.toDouble() / SMOOTHING_TAU_NANOS)
					previous + alpha * (windowRate - previous)
				}
			}
		lastRateNanos = now
	}

	private fun secondsLeft(
		now: Long,
		sincePassStart: Long,
		workDone: Int,
		workTotal: Int,
		modelChanged: Boolean,
	): Long? {
		val rate = smoothedRate
		if (sincePassStart < WARMUP_NANOS || rate == null || rate <= 0.0) return null
		val rawSeconds = (max(0, workTotal - workDone) / rate).coerceAtMost(MAX_SECONDS)
		val previous = lastSeconds
		val shown =
			if (previous == null || modelChanged) {
				rawSeconds
			} else {
				val elapsed = (now - lastSecondsNanos) / NANOS_PER_SECOND
				val band = max(MIN_STEP_SECONDS, previous / 10) * (now - lastSecondsNanos) / STEP_NANOS
				val ceiling = previous + band
				val floor = previous - elapsed - band
				rawSeconds.coerceIn(floor, ceiling)
			}.coerceAtLeast(0.0)
		// At the cap the figure is not a measurement: show the percent alone, and take the next
		// estimate raw rather than easing it down from a day.
		if (shown >= MAX_SECONDS) {
			lastSeconds = null
			return null
		}
		lastSeconds = shown
		lastSecondsNanos = now
		return Math.round(shown)
	}

	private companion object {
		val NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1).toDouble()
		val WINDOW_NANOS = TimeUnit.SECONDS.toNanos(15)
		val MIN_SPAN_NANOS = TimeUnit.SECONDS.toNanos(5)
		val WARMUP_NANOS = TimeUnit.SECONDS.toNanos(10)
		val SMOOTHING_TAU_NANOS = TimeUnit.SECONDS.toNanos(5).toDouble()
		val STEP_NANOS = TimeUnit.SECONDS.toNanos(5).toDouble()
		const val MIN_STEP_SECONDS = 5.0
		const val MAX_SECONDS = 24 * 60 * 60.0
	}
}
