package org.appdevforall.codeonthego.indexing.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Aggregates the indexing passes of several services into one [IndexingState].
 *
 * A service calls [openPass] when a pass starts, [Pass.track] for each source job it submits, and
 * closes the pass in a `finally`, so a pass that throws or is cancelled cannot hold the state out of
 * [IndexingState.Idle]. A source id already pending is counted once; a job that supersedes it takes
 * its place without adding to the total. Sources are keyed by id alone, across every pass and
 * service, so a JAR path two services submit is counted once, and the replaced job's completion is
 * ignored. Each tracked job adds to `done` when it completes, whatever
 * its outcome; the work it did stays done and the rest leaves the total, so a job that ends early
 * (skipped as already indexed, failed, cancelled) neither counts as work done nor leaves work behind. The state is [IndexingState.Indexing] while any tracked job is pending or any open
 * pass has tracked a job, and returns to [IndexingState.Idle], with both counts reset, otherwise.
 *
 * Thread-safe.
 */
class IndexingProgressTracker(
	private val clock: () -> Long = System::nanoTime,
) {
	private val lock = Any()
	private val mutableState = MutableStateFlow<IndexingState>(IndexingState.Idle)
	private val openPasses = mutableSetOf<Pass>()
	private val pending = mutableMapOf<String, Job>()
	private var done = 0
	private var total = 0
	private val works = mutableMapOf<String, SourceWork>()
	private var finishedWork = 0.0
	private var finishedClasses = 0L
	private var finishedSymbols = 0L
	private var lastPublishNanos: Long? = null

	// Set when the work model changes shape (a source tracked or superseded, or a source's first
	// measured symbols per class moving the whole total, through its own weight and the average the
	// unmeasured sources take, by more than SHAPE_SHIFT), so the estimator may
	// jump instead of easing. A small JAR's first measurement and plain drift in measured ratios
	// are not changes of shape: hundreds of them arrive in the first tens of seconds.
	private var modelChanged = false

	// While above 0, publishes are held and one runs when it drops back to 0; see [Pass.submitting].
	private var holdDepth = 0
	private var heldPublish = false
	private val estimator = IndexingEtaEstimator(clock)

	/** The current indexing state; see [IndexingProgressTracker]. */
	val state: StateFlow<IndexingState> = mutableState.asStateFlow()

	private val mutableFinishedPasses = MutableStateFlow(0L)

	/**
	 * How many times the state has returned to [IndexingState.Idle] from [IndexingState.Indexing].
	 *
	 * [state] is conflated, so a collector can miss a pass that starts and finishes between two of
	 * its collections. This count only grows, so a collector that sees it change knows at least one
	 * pass finished, however short.
	 */
	val finishedPasses: StateFlow<Long> = mutableFinishedPasses.asStateFlow()

	/** Opens a pass; the caller must close it in a `finally`. */
	fun openPass(): Pass = Pass().also { pass -> synchronized(lock) { openPasses += pass } }

	/** Forgets every open pass and pending job and returns the state to [IndexingState.Idle]. */
	fun reset() {
		synchronized(lock) {
			openPasses.clear()
			pending.clear()
			works.clear()
			publish()
		}
	}

	/** One service's indexing pass, reporting its submitted jobs until it is closed. */
	inner class Pass internal constructor() : Closeable {
		internal var hasTracked = false
			private set

		/**
		 * How many sources this pass added to the total: those it tracked while not already pending,
		 * so not a job it merely folded into another pass's running one.
		 */
		var newlyCounted = 0
			get() = synchronized(lock) { field }
			private set

		/**
		 * Counts [job], which indexes [sourceId], toward the state until it completes. [workTotal] is
		 * the source's amount of work, in class files; 0 if unknown. A job superseding a pending
		 * source replaces its work total and restarts its work done; tracking the job already
		 * pending for [sourceId] again changes nothing.
		 *
		 * [symbolsPerUnit] fixes the weight of each unit of [workTotal] instead of measuring it, for work
		 * not counted in class files: an import counts rows, one symbol each. Such a source stays out of
		 * the average that weighs sources not yet measured.
		 */
		fun track(
			sourceId: String,
			job: Job,
			workTotal: Int = 0,
			symbolsPerUnit: Double? = null,
		) {
			synchronized(lock) {
				if (this !in openPasses) return
				hasTracked = true
				val previous = pending.put(sourceId, job)
				if (previous == null) {
					total++
					newlyCounted++
				}
				// A resubmit folded into the running job (BackgroundIndexer returns it) keeps that
				// job's progress; resetting it would drop the source to its first class file's worth.
				if (previous !== job || sourceId !in works) {
					works[sourceId] = SourceWork(workTotal, symbolsPerUnit)
					modelChanged = true
				}
				publish()
			}
			job.invokeOnCompletion { onCompleted(sourceId, job) }
		}

		/**
		 * Records that [workDone] class files of [sourceId] are finished, as an absolute count, and
		 * that they yielded [symbolsDone] symbols in all. Counts lower than already recorded are
		 * ignored, and so is a source that is not pending. Works after this pass is closed, since a
		 * job can outlive its pass. Publishes at most once a second.
		 *
		 * Symbols are what the writes cost, and class files differ widely in them (android.jar has
		 * about 20 per class, most libraries about 4), so the symbols per class file a source has
		 * shown weigh its remaining class files; see [IndexingEtaEstimator]. Without symbol counts
		 * every class file weighs the same.
		 *
		 * With [job], the report counts only while that job is the one pending for [sourceId]: a
		 * superseded job keeps reporting until its next emit sees the cancellation, and its higher
		 * counts would otherwise stick to its replacement.
		 */
		fun reportWork(
			sourceId: String,
			workDone: Int,
			symbolsDone: Int = 0,
			job: Job? = null,
		) {
			synchronized(lock) {
				val work = works[sourceId] ?: return
				val current = pending[sourceId] ?: return
				if (job != null && job !== current) return
				val classes = workDone.coerceIn(work.classesDone, work.classTotal)
				val symbols = maxOf(symbolsDone, work.symbolsDone)
				if (classes == work.classesDone && symbols == work.symbolsDone) return
				val firstMeasured = !work.hasSymbols && symbols > 0 && classes > 0
				val totalBefore = if (firstMeasured) totalWork() else 0.0
				work.classesDone = classes
				work.symbolsDone = symbols
				if (firstMeasured && abs(totalWork() - totalBefore) > SHAPE_SHIFT * totalBefore) modelChanged = true
				val last = lastPublishNanos
				if (last == null || clock() - last >= PUBLISH_INTERVAL_NANOS) publish()
			}
		}

		/**
		 * Runs [block], which submits and [track]s this pass's jobs, holding every publish until it
		 * returns and then publishing once. A job can finish before the next one is tracked (a
		 * one-class JAR); published at once, its completion would read as nearly all done, and the
		 * percent, which never falls, would stay there. Completions and reports during [block] are
		 * still recorded; only their publishing waits.
		 */
		fun <T> submitting(block: () -> T): T {
			synchronized(lock) { holdDepth++ }
			try {
				return block()
			} finally {
				synchronized(lock) {
					holdDepth--
					if (holdDepth == 0 && heldPublish) {
						heldPublish = false
						publish()
					}
				}
			}
		}

		override fun close() {
			synchronized(lock) {
				if (openPasses.remove(this)) {
					publish()
				}
			}
		}
	}

	private fun onCompleted(
		sourceId: String,
		job: Job,
	) {
		synchronized(lock) {
			if (!pending.remove(sourceId, job)) return
			done++
			works.remove(sourceId)?.let { work ->
				// Credited whole, the work a job never did would read as a burst of work done: the rate
				// would spike and the time left drop (ADFA-7443, a resubmit that skips an indexed JAR).
				val ratio = work.ratio ?: averageRatio()
				val totalBefore = totalWork() + work.classTotal * ratio
				finishedWork += if (work.hasSymbols) work.symbolsDone.toDouble() else work.classesDone * ratio
				val dropped = (work.classTotal - work.classesDone) * ratio
				if (dropped > SHAPE_SHIFT * totalBefore) modelChanged = true
				if (work.measured) {
					finishedClasses += work.classesDone
					finishedSymbols += work.symbolsDone
				}
			}
			publish()
		}
	}

	private fun publish() {
		if (holdDepth > 0) {
			heldPublish = true
			return
		}
		if (pending.isNotEmpty() || openPasses.any { it.hasTracked }) {
			var workTotal = finishedWork
			var workDone = finishedWork
			val average = averageRatio()
			for (work in works.values) {
				val ratio = work.ratio ?: average
				workTotal += work.classTotal * ratio
				workDone += if (work.hasSymbols) work.symbolsDone.toDouble() else work.classesDone * ratio
			}
			val estimate = estimator.update(workDone.roundToInt(), workTotal.roundToInt(), modelChanged)
			modelChanged = false
			lastPublishNanos = clock()
			mutableState.value = IndexingState.Indexing(done, total, estimate.percent, estimate.secondsLeft)
		} else {
			done = 0
			total = 0
			finishedWork = 0.0
			finishedClasses = 0
			finishedSymbols = 0
			lastPublishNanos = null
			modelChanged = false
			estimator.reset()
			if (mutableState.value is IndexingState.Indexing) {
				mutableFinishedPasses.value++
			}
			mutableState.value = IndexingState.Idle
		}
	}

	/** The whole pass's work, as [publish] counts it. */
	private fun totalWork(): Double {
		val average = averageRatio()
		return finishedWork + works.values.sumOf { it.classTotal * (it.ratio ?: average) }
	}

	/** Symbols per class file over every source that has reported both, or 1 if none has. */
	private fun averageRatio(): Double {
		var classes = finishedClasses
		var symbols = finishedSymbols
		for (other in works.values) {
			if (other.measured) {
				classes += other.classesDone
				symbols += other.symbolsDone
			}
		}
		return if (classes > 0) symbols.toDouble() / classes else 1.0
	}

	private class SourceWork(
		val classTotal: Int,
		private val symbolsPerUnit: Double? = null,
	) {
		var classesDone = 0
		var symbolsDone = 0
		val hasSymbols get() = symbolsDone > 0 && classesDone > 0

		/** Whether this source's symbols per class file come from its own reports, to average with others. */
		val measured get() = symbolsPerUnit == null && hasSymbols

		/** This source's symbols per unit of work: fixed, or its own measure once it has reported both. */
		val ratio: Double? get() = symbolsPerUnit ?: if (hasSymbols) symbolsDone.toDouble() / classesDone else null
	}

	private companion object {
		val PUBLISH_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1)

		/** The share of the total a first measurement must move to count as a change of shape. */
		const val SHAPE_SHIFT = 0.05
	}
}
