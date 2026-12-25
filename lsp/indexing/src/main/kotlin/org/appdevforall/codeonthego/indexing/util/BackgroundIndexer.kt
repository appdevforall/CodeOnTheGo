package org.appdevforall.codeonthego.indexing.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.memprof.Memprof
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * Callback for tracking indexing progress.
 * Implementations must be thread-safe.
 */
fun interface IndexingProgressListener {
	/**
	 * Called with progress updates during indexing.
	 *
	 * @param sourceId The source being indexed.
	 * @param event    What happened.
	 */
	fun onProgress(
		sourceId: String,
		event: IndexingEvent,
	)
}

sealed class IndexingEvent {
	data object Started : IndexingEvent()

	data class Progress(
		val processed: Int,
	) : IndexingEvent()

	data class Completed(
		val totalIndexed: Int,
	) : IndexingEvent()

	data class Failed(
		val error: Throwable,
	) : IndexingEvent()

	/**
	 * The source was not indexed: it already was, or it changed while it was read
	 * ([SourceChangedException]) and is left for the next pass.
	 */
	data object Skipped : IndexingEvent()
}

/**
 * Thrown by a provider's flow when its source changed while it was read, an expected race rather than
 * a failure. [BackgroundIndexer] logs it at INFO without a stack trace and reports
 * [IndexingEvent.Skipped]; the source's fingerprint is not recorded, so the next pass indexes it again.
 */
open class SourceChangedException(
	message: String,
) : Exception(message)

/**
 * Runs indexing operations in the background.
 */
class BackgroundIndexer<T : Indexable>(
	private val index: Index<T>,
	parentScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : Closeable {
	/** Named apart from any per-source [Job] a call to [indexSource] launches, so it can't be shadowed. */
	private val supervisor = SupervisorJob(parentScope.coroutineContext[Job])
	private val scope = CoroutineScope(parentScope.coroutineContext + supervisor)

	companion object {
		private val log = LoggerFactory.getLogger(BackgroundIndexer::class.java)
		private const val BATCH_SIZE = 500

		/**
		 * How many sources index at once. Each holds its read-ahead in memory while it waits for the
		 * index's lock, so without a limit the heap a pass needs grows with the number of its sources.
		 * ponytail: a fixed count, not tuned on a phone; make it depend on the heap if it costs speed.
		 */
		internal const val MAX_CONCURRENT_SOURCES = 4
	}

	/** Taken after a superseded pass is joined, so waiting for one never holds a slot. */
	private val sourceSlots = Semaphore(MAX_CONCURRENT_SOURCES)

	var progressListener: IndexingProgressListener? = null

	/** The job currently indexing a source, and the fingerprint it was submitted with. */
	private data class ActiveJob(
		val job: Job,
		val fingerprint: String?,
	)

	private val activeJobs = ConcurrentHashMap<String, ActiveJob>()

	/**
	 * Index a single source. The [provider] returns a [Flow] that is
	 * collected on [Dispatchers.IO] and inserted in batches through
	 * [Index.insertAll]; with a [fingerprint], the whole flow goes through
	 * [Index.insertSource] instead, which replaces the source's entries and
	 * records the fingerprint only on success.
	 *
	 * If [skipIfExists] is true and the source is already indexed, this is a
	 * no-op. With a [fingerprint], "already indexed" means the index holds
	 * that same fingerprint for the source, so a source whose content changed
	 * at the same id is re-indexed; without one, it means the index holds any
	 * entry from the source.
	 *
	 * A source already being indexed by a still-running job submitted with the same
	 * [fingerprint] is left alone rather than restarted: that job will produce the same
	 * result, so cancelling and resubmitting it would only throw away its progress. A
	 * source being indexed under a different fingerprint (its content changed again before
	 * the previous pass finished) is handled by cancelling and joining that job before this
	 * one writes its rows, so the two passes' writes can never interleave.
	 *
	 * The check for an existing job and the recording of this call's own job in [activeJobs] are
	 * not atomic with each other, so two overlapping calls for the same [sourceId] could each
	 * decide independently to proceed. That's safe only because every caller of [indexSource] for
	 * a given index submits through its own single-submitter mutex (see the indexing services'
	 * `indexingMutex`), never concurrently with itself.
	 *
	 * @param sourceId     Identifies the source.
	 * @param skipIfExists Skip if already indexed.
	 * @param fingerprint  Identifies the source's current content, or `null` to not track it.
	 * @param provider     Lambda returning a [Flow] of entries. Resources the flow opens
	 *                     are released when collection completes, fails or is cancelled.
	 * @param importer     With a [fingerprint], writes the source some other way than [provider] (an
	 *                     import of prebuilt rows, ADFA-7441) and returns how many entries it wrote. If it
	 *                     throws anything but a cancellation, the failure is logged and [provider] runs instead.
	 * @return The launched job, or the already-running one this call was folded into.
	 */
	fun indexSource(
		sourceId: String,
		skipIfExists: Boolean = true,
		fingerprint: String? = null,
		importer: (suspend (sourceId: String) -> Int)? = null,
		provider: (sourceId: String) -> Flow<T>,
	): Job {
		require(importer == null || fingerprint != null) { "An importer needs a fingerprint" }
		val existing = activeJobs[sourceId]
		if (existing != null && fingerprint != null && fingerprint == existing.fingerprint && existing.job.isActive) {
			log.debug("Skipping resubmit of already-running: {}", sourceId)
			progressListener?.onProgress(sourceId, IndexingEvent.Skipped)
			return existing.job
		}

		val previousJob = existing?.job
		// Signalled as soon as this call supersedes it, rather than only once this job's own
		// coroutine gets scheduled, so a superseded pass starts winding down immediately.
		previousJob?.cancel()

		val job =
			scope.launch(start = CoroutineStart.LAZY) {
				try {
					// Let a superseded pass for this source finish (or actually stop) before
					// this one touches its rows, so the two passes' writes never interleave.
					previousJob?.join()

					sourceSlots.withPermit {
						if (skipIfExists && isIndexed(sourceId, fingerprint)) {
							log.debug("Skipping already-indexed: {}", sourceId)
							progressListener?.onProgress(sourceId, IndexingEvent.Skipped)
							return@launch
						}

						log.info("Indexing: {}", sourceId)

						// insertSource replaces the source's entries itself, without a window where it has none.
						if (fingerprint == null) {
							index.removeBySource(sourceId)
						}

						if (!isActive) return@launch

						progressListener?.onProgress(sourceId, IndexingEvent.Started)

						var count = 0
						val entries =
							provider(sourceId).onEach {
								count++
								if (count % 1000 == 0) {
									progressListener?.onProgress(sourceId, IndexingEvent.Progress(count))
								}
							}
						// The section's procAllocBytes counts the whole process, and sources index concurrently,
						// so each source's figure also holds its neighbours' allocations: an upper bound, not
						// this source's share. Duration and entry count are this source's own.
						Memprof.section("Index library source", sourceId) { span ->
							withContext(Dispatchers.IO) {
								val imported = importer?.let { tryImport(sourceId, it) }
								when {
									imported != null -> count = imported
									fingerprint != null -> index.insertSource(sourceId, fingerprint, entries)
									else -> insertInBatches(entries)
								}
							}
							span.put("entries", count.toLong())
						}

						progressListener?.onProgress(sourceId, IndexingEvent.Completed(count))
						log.info("Indexed {} entries from {}", count, sourceId)
					}
				} catch (e: CancellationException) {
					log.debug("Indexing cancelled: {}", sourceId)
					throw e
				} catch (e: SourceChangedException) {
					log.info("Source changed while indexing, left for the next pass: {} ({})", sourceId, e.message)
					progressListener?.onProgress(sourceId, IndexingEvent.Skipped)
				} catch (e: Exception) {
					log.error("Indexing failed: {}", sourceId, e)
					progressListener?.onProgress(sourceId, IndexingEvent.Failed(e))
				} catch (e: OutOfMemoryError) {
					// Uncaught it would end the app. The source has no fingerprint, so a later pass retries it.
					log.error("Out of memory indexing: {}", sourceId, e)
					progressListener?.onProgress(sourceId, IndexingEvent.Failed(e))
				}
			}

		val active = ActiveJob(job, fingerprint)
		// Recorded before the job starts, so a concurrent call for the same source always sees
		// this job rather than racing to observe it mid-launch.
		activeJobs[sourceId] = active
		// Untrack on completion, not in the body: a job cancelled before it runs never reaches a
		// finally, and a handler added after completion runs at once. Remove only this job: a
		// replacement for the same source may already be registered.
		job.invokeOnCompletion { activeJobs.remove(sourceId, active) }
		job.start()
		return job
	}

	/** Runs [importer] for [sourceId]; returns its entry count, or null after logging a failure other than cancellation. */
	private suspend fun tryImport(
		sourceId: String,
		importer: suspend (String) -> Int,
	): Int? =
		try {
			importer(sourceId)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			log.warn("Import failed, indexing {} from its source instead", sourceId, e)
			null
		}

	/** Inserts [entries] through [Index.insertAll] in batches of [BATCH_SIZE]. */
	private suspend fun insertInBatches(entries: Flow<T>) {
		val batch = ArrayList<T>(BATCH_SIZE)
		var error: Exception? = null
		try {
			entries.collect { entry ->
				batch.add(entry)
				if (batch.size == BATCH_SIZE) {
					try {
						index.insertAll(batch.asSequence())
					} finally {
						batch.clear()
					}
				}
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			// Keep the entries already collected on any failure, then report it. Meant for
			// a failure after the last emit (e.g. EIO closing the JAR); a mid-stream failure
			// also leaves a partial source that containsSource() treats as indexed.
			error = e
		}
		if (batch.isNotEmpty()) index.insertAll(batch.asSequence())
		error?.let { throw it }
	}

	private suspend fun isIndexed(
		sourceId: String,
		fingerprint: String?,
	): Boolean =
		if (fingerprint != null) {
			index.sourceFingerprint(sourceId) == fingerprint
		} else {
			index.containsSource(sourceId)
		}

	/**
	 * Index multiple sources sequentially in the background.
	 *
	 * Each source gets its own coroutine. The [SupervisorJob] ensures
	 * that one failure doesn't cancel the others.
	 *
	 * @param sources The sources to index (e.g. a list of JAR paths).
	 * @param mapper  Maps each source to a (sourceId, Flow) pair.
	 */
	fun <S> indexSources(
		sources: Collection<S>,
		skipIfExists: Boolean = true,
		mapper: (S) -> Pair<String, Flow<T>>,
	): List<Job> =
		sources.map { source ->
			val (sourceId, flow) = mapper(source)
			indexSource(sourceId, skipIfExists) { flow }
		}

	/**
	 * Cancel all in-flight indexing and wait for completion.
	 */
	suspend fun cancelAll() {
		activeJobs.values.toList().forEach { it.job.cancelAndJoin() }
	}

	/**
	 * Wait for all in-flight indexing to complete.
	 */
	suspend fun awaitAll() {
		activeJobs.values.map { it.job }.joinAll()
	}

	/**
	 * Returns the number of currently active indexing jobs.
	 */
	val activeJobCount: Int get() = activeJobs.size

	override fun close() {
		val activeCount = activeJobCount
		if (activeCount > 0) {
			log.warn(
				"Closing indexer with {} active job(s); cancellation is cooperative and close will wait for completion",
				activeCount,
			)
		}
		runBlocking {
			supervisor.cancelAndJoin()
		}
		activeJobs.clear()
	}
}
