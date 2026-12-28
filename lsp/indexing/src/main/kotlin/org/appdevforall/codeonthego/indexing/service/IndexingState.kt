package org.appdevforall.codeonthego.indexing.service

/**
 * Whether source indexing is in flight, as [IndexingServiceManager.state] reports it.
 *
 * Every source (a JAR) is counted once while it is pending, across all services reporting to the
 * same [IndexingProgressTracker].
 */
sealed interface IndexingState {
	/** Nothing is being indexed. */
	data object Idle : IndexingState

	/**
	 * [done] of the [total] sources submitted since the state last left [Idle] have finished,
	 * whether they were indexed, failed or were cancelled.
	 *
	 * [percent] is the share of the work (class files) finished, 0 to 99 and never decreasing within
	 * a pass, or null if no source reported a work total. [secondsLeft] estimates the time left, or
	 * is null until enough progress has been measured.
	 */
	data class Indexing(
		val done: Int,
		val total: Int,
		val percent: Int? = null,
		val secondsLeft: Long? = null,
	) : IndexingState
}
