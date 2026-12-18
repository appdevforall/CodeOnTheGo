package org.appdevforall.codeonthego.handlers.transform

/** The running sync's or build's transform progress (ADFA-7442), held by EditorViewModel. Main thread only. */
class TransformProgress(
	private val estimator: TransformProgressEstimator = TransformProgressEstimator(),
) {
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
	var expectedTotal: Int? = null
		private set
	var lastCount: Int = 0
		private set
	private var generation = 0
	private var noticeChecked = false

	/** Returns the run's generation, for [setExpectedTotal]; a total for an older run is ignored. */
	fun start(
		kind: TransformRunKind,
		key: String,
	): Int {
		this.kind = kind
		this.key = key
		expectedTotal = null
		lastCount = 0
		noticeChecked = false
		estimator.reset()
		generation++
		return generation
	}

	fun setExpectedTotal(
		generation: Int,
		total: Int?,
	) {
		if (generation == this.generation) expectedTotal = total
	}

	fun onCount(
		count: Int,
		nowMs: Long,
	): Snapshot {
		lastCount = count
		estimator.add(count, nowMs)
		return snapshot(nowMs)
	}

	fun snapshot(nowMs: Long): Snapshot =
		Snapshot(lastCount, expectedTotal, estimator.elapsedMs(nowMs), estimator.timeLeft(expectedTotal, nowMs))

	/** True once per run, when the count first reaches [TransformCountStore.MIN_STORED_COUNT]. */
	fun takeNoticeCheck(): Boolean {
		if (noticeChecked || lastCount < TransformCountStore.MIN_STORED_COUNT) return false
		noticeChecked = true
		return true
	}

	companion object {
		/** After an update not yet noticed; never on a fresh install, which would read "again". */
		fun shouldShowNotice(
			storedUpdateTime: Long,
			lastUpdateTime: Long,
			firstInstallTime: Long,
		): Boolean = storedUpdateTime != lastUpdateTime && lastUpdateTime > firstInstallTime
	}
}
