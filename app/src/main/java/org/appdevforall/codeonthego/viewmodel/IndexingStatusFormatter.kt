package org.appdevforall.codeonthego.viewmodel

import org.appdevforall.codeonthego.indexing.service.IndexingState

/**
 * Builds the editor's indexing status text. The string lookups are lambdas so this stays free of
 * Android and unit-testable.
 */
object IndexingStatusFormatter {
	/** Seconds at or above which the estimate is shown in minutes. */
	private const val SECONDS_PER_MINUTE = 60L

	/**
	 * Formats [state]: the JAR counts while no percentage is known, then the percentage, then the
	 * time left once there is an estimate. Under a minute reads "less than a minute"; from there the
	 * minutes are rounded half up, so 90 s is "about 2 min".
	 */
	fun format(
		state: IndexingState.Indexing,
		jarCounts: (done: Int, total: Int) -> String,
		percent: (percent: Int) -> String,
		percentWithEta: (percent: Int, timeLeft: String) -> String,
		lessThanMinute: () -> String,
		minutesLeft: (minutes: Int) -> String,
	): String {
		val pct = state.percent ?: return jarCounts(state.done, state.total)
		val seconds = state.secondsLeft ?: return percent(pct)
		val timeLeft =
			if (seconds < SECONDS_PER_MINUTE) {
				lessThanMinute()
			} else {
				minutesLeft(((seconds + SECONDS_PER_MINUTE / 2) / SECONDS_PER_MINUTE).toInt())
			}
		return percentWithEta(pct, timeLeft)
	}
}
