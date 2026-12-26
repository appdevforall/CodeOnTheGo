package org.appdevforall.codeonthego.handlers.transform

/** What the status line says about the time left (ADFA-7442). */
sealed interface TimeLeft {
	data object Hidden : TimeLeft

	/** No run of this key has finished before, so there is nothing to estimate from. */
	data object FirstRun : TimeLeft

	data class Minutes(
		val minutes: Int,
	) : TimeLeft

	data object AlmostDone : TimeLeft
}

/** The running sync's or build's transform progress (ADFA-7442), held by EditorViewModel. Main thread only. */
class TransformProgress {
	data class Snapshot(
		val count: Int,
		val expectedTotal: Int?,
		val elapsedMs: Long,
		val timeLeft: TimeLeft,
	)

	var kind: TransformRunKind? = null
		private set
	var key: String? = null
		private set
	val expectedTotal: Int?
		get() = expected?.total
	var lastCount: Int = 0
		private set
	private var expected: ExpectedRun? = null
	private var expectedLoaded = false
	private var firstCountMs: Long? = null
	private var lastCountMs = 0L
	private var generation = 0
	private var noticeChecked = false

	/** From the first count to the last; what the next run's time left is measured against. */
	val durationMs: Long
		get() = firstCountMs?.let { lastCountMs - it } ?: 0L

	/** Returns the run's generation, for [setExpected]; a total for an older run is ignored. */
	fun start(
		kind: TransformRunKind,
		key: String,
	): Int {
		this.kind = kind
		this.key = key
		expected = null
		expectedLoaded = false
		lastCount = 0
		firstCountMs = null
		noticeChecked = false
		generation++
		return generation
	}

	fun setExpected(
		generation: Int,
		run: ExpectedRun?,
	) {
		if (generation != this.generation) return
		expected = run
		expectedLoaded = true
	}

	fun onCount(
		count: Int,
		nowMs: Long,
	): Snapshot {
		if (firstCountMs == null) firstCountMs = nowMs
		lastCount = count
		lastCountMs = nowMs
		return snapshot(nowMs)
	}

	fun snapshot(nowMs: Long): Snapshot {
		val elapsedMs = firstCountMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
		return Snapshot(lastCount, expectedTotal, elapsedMs, timeLeft(elapsedMs))
	}

	/**
	 * The last full run's duration less the time elapsed. Counting steps can't predict it: on a moto g a build reached step 619
	 * of 821 in 46 s, then took 130 s for the rest, since dexing a large jar takes far longer than unpacking an AAR.
	 */
	private fun timeLeft(elapsedMs: Long): TimeLeft {
		if (!expectedLoaded) return TimeLeft.Hidden
		val run = expected ?: return TimeLeft.FirstRun
		val leftMs = (run.durationMs ?: return TimeLeft.Hidden) - elapsedMs
		if (leftMs < MINUTE_MS) return TimeLeft.AlmostDone
		return TimeLeft.Minutes(Math.round(leftMs / MINUTE_MS.toDouble()).toInt())
	}

	/** True once per run, when the count first reaches [TransformCountStore.MIN_STORED_COUNT]. */
	fun takeNoticeCheck(): Boolean {
		if (noticeChecked || lastCount < TransformCountStore.MIN_STORED_COUNT) return false
		noticeChecked = true
		return true
	}

	companion object {
		private const val MINUTE_MS = 60_000L

		/** After an update not yet noticed; never on a fresh install, which would read "again". */
		fun shouldShowNotice(
			storedUpdateTime: Long,
			lastUpdateTime: Long,
			firstInstallTime: Long,
		): Boolean = storedUpdateTime != lastUpdateTime && lastUpdateTime > firstInstallTime
	}
}
