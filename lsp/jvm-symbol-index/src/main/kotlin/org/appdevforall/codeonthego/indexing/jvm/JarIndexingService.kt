package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.indexing.IndexSessionLifetime
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.service.IndexingService
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.projects.reportUnreadableClasspathJars
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Paths
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Base [IndexingService] for a persistent [JvmSymbolIndex] over a set of JARs derived from the
 * project model.
 *
 * Owns the index instance, the single-submitter mutex that serializes [refresh] passes, and the
 * fingerprint-driven reindex loop: only a JAR whose [jarFingerprint] changed since it was last
 * indexed is re-scanned, and [JvmSymbolIndex.optimizeAfter] runs once the whole pass finishes. A
 * subclass supplies [indexKey], [dbName], [indexName] and [jarsToIndex].
 *
 * Every pass reports the JARs it submits to [progressTracker] and closes its tracker pass in a
 * `finally`, so a pass that throws or is cancelled cannot leave the indexing state stuck.
 *
 * A JAR whose scan throws [UnreadableJarException] (see [CombinedJarScanner.scan]) is recorded and
 * rethrown, so [BackgroundIndexer][org.appdevforall.codeonthego.indexing.util.BackgroundIndexer]
 * logs the failure and writes no fingerprint for it, which makes the next pass retry it. Once the
 * pass's jobs have all finished, every recorded JAR is passed through [unreadableJarFilter] - which
 * a caller shares across every service built against the same project session (typically
 * [IndexingServiceManager.filterNewlyUnreadableJars][org.appdevforall.codeonthego.indexing.service.IndexingServiceManager.filterNewlyUnreadableJars])
 * so a JAR already reported this session is not reported again - and [unreadableJarReporter] is
 * called once with the names of whatever [unreadableJarFilter] returns, or not at all if that is
 * empty. The JAR is still retried every pass either way, since retry depends only on the missing
 * fingerprint. A JAR deleted between [jarsToIndex] and its scan also gets no fingerprint, but is
 * neither recorded nor reported.
 *
 * The scope carries a [SupervisorJob] and a [CoroutineExceptionHandler]: a [refresh] whose
 * [jarsToIndex] throws logs the failure instead of cancelling the scope, so a later [refresh]
 * still runs its pass.
 */
abstract class JarIndexingService(
	protected val context: Context,
	private val progressTracker: IndexingProgressTracker,
	private val workspaceSupplier: () -> Workspace? = { ProjectManagerImpl.getInstance().workspace },
	private val unreadableJarReporter: (List<String>) -> Unit = ::reportUnreadableClasspathJars,
	private val unreadableJarFilter: (Collection<String>) -> List<String> = { it.toList() },
	private val indexFactory: (Context, String, String, IndexSessionLifetime?) -> JvmSymbolIndex = JvmSymbolIndex::createSqliteIndex,
) : IndexingService {
	companion object {
		private val log = LoggerFactory.getLogger(JarIndexingService::class.java)
	}

	/** Key this service's index is registered under. */
	protected abstract val indexKey: IndexKey<JvmSymbolIndex>

	/** Database file backing this service's index. */
	protected abstract val dbName: String

	/** Index name within [dbName]. */
	protected abstract val indexName: String

	override val providedKeys: List<IndexKey<*>> get() = listOf(indexKey)

	/** Every JAR that should be indexed and visible for the current [workspace]. */
	protected abstract fun jarsToIndex(workspace: Workspace): Set<String>

	private var jarIndex: JvmSymbolIndex? = null
	private val indexingMutex = Mutex()
	private val coroutineScope =
		CoroutineScope(
			SupervisorJob() +
				Dispatchers.Default +
				CoroutineExceptionHandler { _, throwable ->
					log.error("[{}] Unhandled exception while indexing", id, throwable)
				},
		)

	override suspend fun initialize(registry: IndexRegistry) {
		val jvmIndex = indexFactory(context, dbName, indexName, registry.lifetime)

		this.jarIndex = jvmIndex
		registry.register(indexKey, jvmIndex)
		log.info("[{}] index initialized", id)
	}

	/**
	 * Submits a reindex pass under the single-submitter mutex, then optimizes once it completes.
	 *
	 * Returns the pass's job, which completes once every JAR it submitted is indexed.
	 */
	fun refresh(): Job =
		coroutineScope.launch {
			progressTracker.openPass().use { pass ->
				val unreadableJars = Collections.synchronizedSet(linkedSetOf<String>())
				val jobs = indexingMutex.withLock { reindex(pass, unreadableJars) }
				completePass(jobs, pass.newlyCounted)
				if (unreadableJars.isNotEmpty()) {
					val newlyUnreadable = unreadableJarFilter(unreadableJars)
					if (newlyUnreadable.isNotEmpty()) {
						unreadableJarReporter(newlyUnreadable.map { File(it).name }.distinct())
					}
				}
			}
		}

	/**
	 * Waits for [jobs], every JAR one pass submitted, then optimizes the index; runs outside the mutex.
	 *
	 * [newlyCounted] is how many of [jobs] the pass added to the progress total rather than folded
	 * into another pass's still-running jobs.
	 */
	protected open suspend fun completePass(
		jobs: List<Job>,
		newlyCounted: Int,
	) {
		jarIndex?.optimizeAfter(jobs)
	}

	/**
	 * Submits every JAR whose fingerprint changed since it was last indexed, tracking each on [pass],
	 * and returns the submitted jobs. A JAR whose scan cannot open it has its path added to
	 * [unreadableJars].
	 */
	private suspend fun reindex(
		pass: IndexingProgressTracker.Pass,
		unreadableJars: MutableSet<String>,
	): List<Job> {
		val index =
			this.jarIndex ?: run {
				log.warn("[{}] Not indexing. Index not initialized.", id)
				return emptyList()
			}

		val workspace =
			workspaceSupplier() ?: run {
				log.warn("[{}] Not indexing. Workspace model not available.", id)
				return emptyList()
			}

		val jars = jarsToIndex(workspace)
		log.info("[{}] {} JARs found", id, jars.size)

		/*
		 * Step 1: Set the active set - this is instant. JARs not in the set become invisible to
		 * queries; JARs in the set that are already cached become visible immediately.
		 */
		index.setActiveSources(jars)

		/*
		 * Step 2: Index any JAR that is not cached, or was cached with a different fingerprint:
		 * a JAR rebuilt at the same path (a snapshot, a local file dependency) is re-scanned.
		 * Newly cached JARs are automatically visible because they're already in the active set.
		 *
		 * The fingerprints are read once, before this pass starts any job: a per-JAR read waits on
		 * the index lock behind every batch the jobs submitted so far are writing, which stretched
		 * the submission of 404 JARs to minutes and grew the progress total one JAR at a time.
		 */
		val indexedFingerprints = index.sourceFingerprints()
		val toIndex =
			jars.mapNotNull { jarPath ->
				val fingerprint = jarFingerprint(File(jarPath))
				if (indexedFingerprints[jarPath] != fingerprint) jarPath to fingerprint else null
			}
		// Every total is known before the first job runs: counting inside the submit loop would grow
		// the total one JAR at a time while earlier jobs report, and the percent, which never falls,
		// would latch against a partial total.
		val classFiles =
			withContext(Dispatchers.IO) {
				toIndex.map { (jarPath, _) -> async { CombinedJarScanner.countClassFiles(Paths.get(jarPath)) } }.awaitAll()
			}
		val jobs = mutableListOf<Job>()
		// Every total is registered before any publish, so a job finishing mid-loop can't latch the percent.
		pass.submitting {
			for ((i, entry) in toIndex.withIndex()) {
				val (jarPath, fingerprint) = entry
				// Set once the job exists; until then (a job can start before indexSource returns) its
				// reports are skipped, which costs nothing since counts are absolute.
				val ownJob = AtomicReference<Job?>()
				val job =
					index.indexSource(jarPath, skipIfExists = true, fingerprint = fingerprint) { sourceId ->
						val classFilesDone = AtomicInteger()
						val symbolsDone = AtomicInteger()
						scanTrackingUnreadable(jarPath, sourceId, unreadableJars) {
							val classes = classFilesDone.incrementAndGet()
							ownJob.get()?.let { pass.reportWork(jarPath, classes, symbolsDone.get(), it) }
						}.onEach { symbolsDone.incrementAndGet() }
					}
				ownJob.set(job)
				pass.track(jarPath, job, classFiles[i])
				jobs += job
			}
		}

		if (jobs.isNotEmpty()) {
			log.info("[{}] {} new or changed JARs submitted for background indexing", id, jobs.size)
		} else {
			log.info("[{}] All JARs already cached, nothing to index", id)
		}
		return jobs
	}

	override fun close() {
		coroutineScope.cancelIfActive("$id indexing service closed")
		jarIndex?.close()
		jarIndex = null
	}

	/**
	 * Scans [jarPath], adding it to [unreadableJars] and rethrowing if the scan throws
	 * [UnreadableJarException]. The caller's collection of the returned flow, not this call
	 * itself, is what actually runs the scan. [onClassFile] is called per class file scanned.
	 */
	private fun scanTrackingUnreadable(
		jarPath: String,
		sourceId: String,
		unreadableJars: MutableSet<String>,
		onClassFile: () -> Unit,
	): Flow<JvmSymbol> =
		CombinedJarScanner.scan(Paths.get(jarPath), sourceId, onClassFile).catch { e ->
			if (e is UnreadableJarException) unreadableJars += jarPath
			throw e
		}
}

/**
 * Identifies the content of [jar] by its size and last-modified time, which a rewrite of the file
 * changes without the cost of reading it. Stats the file, so never call it on the main thread.
 *
 * Accepted limitation: a rewrite that keeps the exact same size and lands within the
 * filesystem's modification-time granularity (a second on some filesystems) produces the same
 * fingerprint as the original, so that rewrite goes undetected.
 */
internal fun jarFingerprint(jar: File): String = "${jar.length()}:${jar.lastModified()}"
