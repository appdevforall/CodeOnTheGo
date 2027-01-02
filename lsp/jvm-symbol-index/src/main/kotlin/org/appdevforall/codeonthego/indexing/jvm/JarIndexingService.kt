package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.yield
import org.appdevforall.codeonthego.indexing.IndexSessionLifetime
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.PathRecord
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.service.IndexingService
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.projects.reportUnreadableClasspathJars
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.sqlite.CoGoSQLite
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Base [IndexingService] for a persistent [JvmSymbolIndex] over a set of JARs derived from the
 * project model.
 *
 * Owns the index instance, the single-submitter mutex that serializes [refresh] passes, and the
 * reindex loop: each JAR's path is linked to the [identity][JarContentIdentity] of its classes, read
 * again only when its [stat][jarFingerprint] changed, and each identity not yet indexed is scanned
 * once, so a library several projects share is indexed once. [JvmSymbolIndex.optimizeAfter] runs once
 * the whole pass finishes. A subclass supplies [indexKey], [dbName], [indexName] and [jarsToIndex].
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
 * neither recorded nor reported. So does a JAR whose scan finds it rewritten since the pass read its
 * identity ([JarChangedException]); the next pass reads the identity again.
 *
 * The scope carries a [SupervisorJob] and a [CoroutineExceptionHandler]: a [refresh] whose
 * [jarsToIndex] throws logs the failure instead of cancelling the scope, so a later [refresh]
 * still runs its pass.
 *
 * [clock] gives the time a pass marks its sources used at; pruning compares against it.
 *
 * [prebuiltLibraries] gives the libraries CoGo ships prebuilt (ADFA-7441), read once, on the first pass.
 * A source whose identity it lists is imported instead of scanned, and scanned if the import fails.
 * A pass submits those sources first, largest first, so android.jar, the one every project needs and the
 * longest to import, starts at once.
 *
 * [scanJar] scans a JAR's path for the identity the pass read.
 */
abstract class JarIndexingService(
	protected val context: Context,
	private val progressTracker: IndexingProgressTracker,
	private val workspaceSupplier: () -> Workspace? = { ProjectManagerImpl.getInstance().workspace },
	private val unreadableJarReporter: (List<String>) -> Unit = ::reportUnreadableClasspathJars,
	private val unreadableJarFilter: (Collection<String>) -> List<String> = { it.toList() },
	private val indexFactory: (Context, String, String, IndexSessionLifetime?) -> JvmSymbolIndex = { c, db, name, lifetime ->
		JvmSymbolIndex.createSqliteIndex(c, db, name, lifetime, contentIdentity = true)
	},
	private val clock: () -> Long = System::currentTimeMillis,
	private val prebuiltLibraries: () -> PrebuiltLibraries? = { null },
) : IndexingService {
	companion object {
		private val log = LoggerFactory.getLogger(JarIndexingService::class.java)

		/** Reads JAR identities four at a time; each read is the JAR's central directory. */
		private val hashDispatcher = Dispatchers.IO.limitedParallelism(4)

		/** N: how long a source may go unused before it is pruned (Decisions). */
		internal const val PRUNE_AFTER_MS = 30L * 24 * 60 * 60 * 1000
	}

	/** Key this service's index is registered under. */
	protected abstract val indexKey: IndexKey<JvmSymbolIndex>

	/** Database file backing this service's index. */
	protected abstract val dbName: String

	/**
	 * The file an earlier CoGo kept this index in with Android's SQLite, before [dbName] (ADFA-7451).
	 * It is deleted before the index opens, so the index rebuilds under our SQLite.
	 */
	protected open val androidSQLiteDbName: String? = null

	/** Index name within [dbName]. */
	protected abstract val indexName: String

	override val providedKeys: List<IndexKey<*>> get() = listOf(indexKey)

	/** Every JAR that should be indexed and visible for the current [workspace]. */
	protected abstract fun jarsToIndex(workspace: Workspace): Set<String>

	private var jarIndex: JvmSymbolIndex? = null

	/**
	 * [prebuiltLibraries], read on first use; null if it fails, so every library is scanned. A
	 * [LinkageError] is caught too: Brotli's native library failing to load throws one.
	 */
	private val prebuilt: PrebuiltLibraries? by lazy {
		try {
			prebuiltLibraries()
		} catch (e: Exception) {
			log.warn("[{}] Prebuilt libraries unavailable; scanning every library", id, e)
			null
		} catch (e: LinkageError) {
			log.warn("[{}] Prebuilt libraries unavailable; scanning every library", id, e)
			null
		}
	}
	private val indexingMutex = Mutex()

	/** Whether this service brought the index's pins up to date with the shipped bundle; once it has, passes skip it. */
	@Volatile
	private var pinsUpdated = false

	/**
	 * Unpins the libraries an earlier bundle pinned that [prebuilt] no longer ships, and moves the pins of
	 * those it still ships to it. Only a fresh install builds the index and pins, so after an app update
	 * this is what lets pruning remove a library the update dropped. A pass that fails or is cancelled
	 * before this completes leaves [pinsUpdated] false, so the next pass tries again.
	 */
	private suspend fun updatePins(
		index: JvmSymbolIndex,
		prebuilt: PrebuiltLibraries,
	) {
		try {
			val unpinned = index.updatePins(prebuilt.bundle, prebuilt.all.mapTo(HashSet()) { it.identity })
			if (unpinned > 0) {
				log.info("[{}] Unpinned {} libraries {} no longer ships", id, unpinned, context.getString(R.string.app_name))
			}
			pinsUpdated = true
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			log.warn("[{}] Could not update the pins of prebuilt libraries", id, e)
		}
	}

	/** The JARs of the last pass that linked them; pruning never removes their sources. */
	@Volatile
	private var activeJars: Set<String> = emptySet()

	/** What a [reindex] pass submitted, and whether it linked the current JARs, which pruning requires. */
	private class ReindexResult(
		val jobs: List<Job>,
		val linked: Boolean,
	) {
		companion object {
			val NOT_LINKED = ReindexResult(emptyList(), false)
		}
	}

	private val coroutineScope =
		CoroutineScope(
			SupervisorJob() +
				Dispatchers.Default +
				CoroutineExceptionHandler { _, throwable ->
					log.error("[{}] Unhandled exception while indexing", id, throwable)
				},
		)

	override suspend fun initialize(registry: IndexRegistry) {
		androidSQLiteDbName?.let { old ->
			if (CoGoSQLite.deleteAndroidSQLiteFile(context, old)) {
				log.info("[{}] deleted {}, which Android's SQLite wrote; the index rebuilds in {}", id, old, dbName)
			}
		}
		val jvmIndex = indexFactory(context, dbName, indexName, registry.lifetime)

		this.jarIndex = jvmIndex
		registry.register(indexKey, jvmIndex)
		log.info("[{}] index initialized", id)
	}

	/**
	 * Submits a reindex pass under the single-submitter mutex, then optimizes once it completes, then
	 * prunes if the pass linked the current JARs.
	 *
	 * Returns the pass's job, which completes once every JAR it submitted is indexed and the prune ran.
	 */
	fun refresh(): Job =
		coroutineScope.launch {
			val linked =
				progressTracker.openPass().use { pass ->
					val unreadableJars = Collections.synchronizedSet(linkedSetOf<String>())
					val result = indexingMutex.withLock { reindex(pass, unreadableJars) }
					completePass(result.jobs, pass.newlyCounted)
					if (unreadableJars.isNotEmpty()) {
						val newlyUnreadable = unreadableJarFilter(unreadableJars)
						if (newlyUnreadable.isNotEmpty()) {
							unreadableJarReporter(newlyUnreadable.map { File(it).name }.distinct())
						}
					}
					result.linked
				}
			if (linked) prune()
		}

	/**
	 * Unlinks recorded paths whose file is gone and detaches every source no current JAR reaches that is
	 * unreached or unused for [PRUNE_AFTER_MS], under [indexingMutex] so no pass links meanwhile; then deletes
	 * the detached rows one chunk per transaction outside it, so queries and the next pass interleave, and
	 * optimizes the index. A failure is logged; what is left is retried after the next pass.
	 */
	private suspend fun prune() {
		val index = jarIndex ?: return
		val sources = index.contentSources ?: return
		try {
			val started = System.nanoTime()
			val detached =
				indexingMutex.withLock {
					val active = activeJars
					val gone = withContext(Dispatchers.IO) { sources.pathRecords().keys.filter { it !in active && !File(it).exists() } }
					sources.unlinkPaths(gone)
					sources.detachPrunable(active, clock() - PRUNE_AFTER_MS)
				}
			var longestChunkMs = 0L
			for (sid in detached) {
				do {
					val chunkStarted = System.nanoTime()
					val done = sources.dropDetachedChunk(sid)
					longestChunkMs = maxOf(longestChunkMs, (System.nanoTime() - chunkStarted) / 1_000_000)
					yield()
				} while (!done)
			}
			if (detached.isNotEmpty()) {
				index.optimize()
				val totalMs = (System.nanoTime() - started) / 1_000_000
				log.info("[{}] Pruned {} sources in {} ms; longest chunk {} ms", id, detached.size, totalMs, longestChunkMs)
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			log.warn("[{}] Pruning failed", id, e)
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
	 * Links every JAR's path to its [identity][JarContentIdentity] and submits each identity not yet
	 * indexed, tracking each on [pass]. A JAR whose scan cannot open it has its path added to
	 * [unreadableJars].
	 */
	private suspend fun reindex(
		pass: IndexingProgressTracker.Pass,
		unreadableJars: MutableSet<String>,
	): ReindexResult {
		val index =
			this.jarIndex ?: run {
				log.warn("[{}] Not indexing. Index not initialized.", id)
				return ReindexResult.NOT_LINKED
			}
		val sources =
			index.contentSources ?: run {
				log.warn("[{}] Not indexing. Index does not key sources by content.", id)
				return ReindexResult.NOT_LINKED
			}

		val workspace =
			workspaceSupplier() ?: run {
				log.warn("[{}] Not indexing. Workspace model not available.", id)
				return ReindexResult.NOT_LINKED
			}

		val jars = jarsToIndex(workspace)
		log.info("[{}] {} JARs found", id, jars.size)

		/*
		 * Step 1: Set the active set - this is instant. JARs not in the set become invisible to
		 * queries; JARs in the set that are already cached become visible immediately.
		 */
		index.setActiveSources(jars)

		/*
		 * Step 2: link each JAR's path to the identity of its classes, read again only when the JAR's
		 * stat changed, then scan each identity not yet indexed once, under the first of its paths. A
		 * library already indexed for another project is visible at once. The records are read and the
		 * links written in one call each: a per-JAR call waits on the index lock behind every batch the
		 * running jobs write, which stretched the submission of 404 JARs to minutes.
		 */
		val links = identify(jars, sources.pathRecords())
		val notIndexed = sources.linkPaths(links, clock())
		activeJars = jars
		val prebuilt = prebuilt
		if (prebuilt != null && !pinsUpdated) updatePins(index, prebuilt)
		val toIndex =
			links
				.filter { it.identity in notIndexed }
				.groupBy { it.identity }
				.entries
				.sortedByDescending { prebuilt?.get(it.key)?.rows ?: -1 }
				.map { (identity, group) -> Triple(identity, group.minOf { it.path }, prebuilt?.get(identity)) }
		// Every total is known before the first job runs: counting inside the submit loop would grow
		// the total one JAR at a time while earlier jobs report, and the percent, which never falls,
		// would latch against a partial total. An import's work is its rows, from the manifest.
		val classFiles =
			withContext(Dispatchers.IO) {
				toIndex
					.map { (_, jarPath, library) ->
						async { library?.rows ?: CombinedJarScanner.countClassFiles(Paths.get(jarPath)) }
					}.awaitAll()
			}
		val jobs = mutableListOf<Job>()
		// Every total is registered before any publish, so a job finishing mid-loop can't latch the percent.
		pass.submitting {
			for ((i, entry) in toIndex.withIndex()) {
				val (identity, jarPath, library) = entry
				log.info("[{}] {} is {} as {}", id, jarPath, if (library != null) "imported" else "indexed", identity)
				// Set once the job exists; until then (a job can start before indexSource returns) its
				// reports are skipped, which costs nothing since counts are absolute.
				val ownJob = AtomicReference<Job?>()
				// Imports hold the write lock the scans share, so unreported they would read as a stalled
				// rate and a time left of hours (ADFA-7443, seen on the J7 after the index was deleted).
				val importer: (suspend (String) -> Int)? =
					library?.let {
						{
							checkNotNull(prebuilt).importInto(index, identity) { rows ->
								ownJob.get()?.let { pass.reportWork(identity, rows, job = it) }
							}
						}
					}
				val job =
					index.indexSource(identity, skipIfExists = true, fingerprint = identity, importer = importer) { sourceId ->
						val classFilesDone = AtomicInteger()
						val symbolsDone = AtomicInteger()
						scanTrackingUnreadable(jarPath, sourceId, identity, unreadableJars) {
							val classes = classFilesDone.incrementAndGet()
							ownJob.get()?.let { pass.reportWork(identity, classes, symbolsDone.get(), it) }
						}.onEach { symbolsDone.incrementAndGet() }
					}
				ownJob.set(job)
				pass.track(identity, job, classFiles[i], symbolsPerUnit = library?.let { 1.0 })
				jobs += job
			}
		}

		if (jobs.isNotEmpty()) {
			log.info("[{}] {} new or changed JARs submitted for background indexing", id, jobs.size)
		} else {
			log.info("[{}] All JARs already cached, nothing to index", id)
		}
		return ReindexResult(jobs, linked = true)
	}

	/**
	 * Pairs each of [jars] with its stat and identity, taking the identity from [records] when the stat
	 * matches the one recorded with it, and reading the JAR otherwise. A recorded
	 * [path identity][JarContentIdentity.PATH_PREFIX] is never reused: it may come from a JAR that
	 * could not be opened for a moment, whose scan would then fail on every pass.
	 */
	private suspend fun identify(
		jars: Set<String>,
		records: Map<String, PathRecord>,
	): List<PathLink> =
		withContext(hashDispatcher) {
			jars
				.map { path ->
					async {
						val jar = File(path)
						val stat = jarFingerprint(jar)
						val record = records[path]
						val known =
							when (stat) {
								record?.pendingStat -> record?.pendingIdentity
								record?.stat -> record?.identity
								else -> null
							}
						val reusable = known?.takeUnless { it.startsWith(JarContentIdentity.PATH_PREFIX) }
						PathLink(path, stat, reusable ?: JarContentIdentity.identityOf(jar))
					}
				}.awaitAll()
		}

	override fun close() {
		coroutineScope.cancelIfActive("$id indexing service closed")
		jarIndex?.close()
		jarIndex = null
	}

	/**
	 * Scans [jarPath] for [identity], the one the pass read, through [CombinedJarScanner.scan], which
	 * checks it against the file it opened, calling [onClassFile] per class file scanned. Open so a
	 * test can rewrite the JAR before the scan.
	 */
	internal open fun scanJar(
		jarPath: Path,
		sourceId: String,
		identity: String,
		onClassFile: (() -> Unit)? = null,
	): Flow<JvmSymbol> = CombinedJarScanner.scan(jarPath, sourceId, expectedIdentity = identity, onClassFile)

	/**
	 * Scans [jarPath], adding it to [unreadableJars] and rethrowing if the scan throws
	 * [UnreadableJarException]. The caller's collection of the returned flow, not this call
	 * itself, is what actually runs the scan. [onClassFile] is called per class file scanned.
	 */
	private fun scanTrackingUnreadable(
		jarPath: String,
		sourceId: String,
		identity: String,
		unreadableJars: MutableSet<String>,
		onClassFile: () -> Unit,
	): Flow<JvmSymbol> =
		scanJar(Paths.get(jarPath), sourceId, identity, onClassFile).catch { e ->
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
