package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.joinAll
import org.appdevforall.codeonthego.indexing.FilteredIndex
import org.appdevforall.codeonthego.indexing.IndexSessionLifetime
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.ContentAddressedSources
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.api.IndexQueryBuilder
import org.appdevforall.codeonthego.indexing.api.WritableIndex
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_COMPLETION
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_CONTAINING_CLASS
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_KIND
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_NAME
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_PACKAGE
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_RECEIVER_TYPE
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex.Companion.DB_NAME_DEFAULT
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex.Companion.INDEX_NAME_LIBRARY
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import java.io.Closeable
import java.io.File

/**
 * An index of symbols from JVM source and binary files.
 *
 * Its [package tree][subpackages] holds the packages of the active sources' top-level class files.
 * Its queries and package lookups block on disk I/O over a persistent backing index, so never call
 * them on the main thread.
 */
open class JvmSymbolIndex(
	private val backing: Index<JvmSymbol>,
	private val indexer: BackgroundIndexer<JvmSymbol>,
) : FilteredIndex<JvmSymbol>(backing),
	WritableIndex<JvmSymbol> by backing,
	Closeable {
	companion object {
		/** Kind names as the descriptor stores them, for set-membership predicates. */
		private val CLASSIFIER_KIND_NAMES = JvmSymbolKind.CLASSIFIER_KINDS.map { it.name }
		private val CALLABLE_KIND_NAMES = JvmSymbolKind.CALLABLE_KINDS.map { it.name }
		private val JVM_CLASS_KIND_NAMES = JvmSymbolKind.JVM_CLASS_KINDS.map { it.name }

		/** Under our SQLite (ADFA-7451); Android's SQLite wrote `jvm_symbol_index.db`. */
		const val DB_NAME_DEFAULT = "jvm_symbol_index_requery.db"
		const val INDEX_NAME_LIBRARY = "jvm-library-cache"

		/**
		 * Storage format version of the SQLite-backed JVM symbol and Kotlin file metadata indexes.
		 *
		 * Bump it whenever the index schema or any scanner's output changes: an install holding a
		 * different version drops its rows and re-indexes every source, which is the only way rows
		 * produced by an older scanner get replaced. [KtFileMetadataIndex] shares it because a
		 * source file's symbols are re-indexed only when its metadata row says so; dropping the
		 * symbols alone would leave files recorded as indexed with no symbols.
		 *
		 * Version 3 added the package table: a version 2 file holds symbols with no packages, and an
		 * unchanged source is never re-indexed, so it would answer every package lookup with nothing.
		 *
		 * Version 4 added the `_gen` column that lets a source be re-indexed in place.
		 *
		 * Version 5 keys extension callables by their receiver and stores the key in the payload: a
		 * version 4 source kept only the last of its overloads that differ by receiver alone. It also
		 * stops indexing a top-level class with '$' in its name, such as `Foo$$ViewBinder`, as nested.
		 *
		 * Version 6 (ADFA-7436) stores integer source numbers, integer
		 * kinds and languages, and a payload without the key, source id, short name and package, and
		 * drops the kind, language and exact-name indexes.
		 *
		 * Version 7 (ADFA-7435) keys the JAR indexes' sources by content identity, adds the paths table
		 * that maps each JAR path to its source, and the `_last_used` column that pruning reads.
		 *
		 * Version 8 (ADFA-7439) stores each row's [CompletionCandidate] and indexes candidates by name.
		 *
		 * Version 9 (ADFA-7485) drops the key index, which no query used, and a payload that repeated
		 * the kind, language, containing class and receiver type columns, and the name the key spells.
		 * It stores each package and containing class once and refers to it by number.
		 *
		 * Version 10 (ADFA-7485) keys rows by a 64-bit hash of the key, stores the key without its
		 * containing class, and indexes the name with COLLATE NOCASE instead of a second, lowercased column.
		 */
		const val FORMAT_VERSION = 10

		/**
		 * Create (or get) a JVM symbol index backed by SQLite.
		 *
		 * @param context The context to use for accessing the SQLite database.
		 * @param dbName The name of the database. Defaults to [DB_NAME_DEFAULT].
		 * @param indexName The name of the index. Defaults to [INDEX_NAME_LIBRARY].
		 * @param lifetime The project session owning the index, or null if it has none.
		 * @param contentIdentity Whether sources are keyed by content; true for the JAR indexes.
		 * @param writeSettings How the index writes. [IndexWriteSettings.BULK] suits an index filled by
		 *   passes that end in [optimizeAfter], which truncates the log; one updated file by file, such
		 *   as the Kotlin source index, needs the defaults, or its log grows to about 40 MB.
		 *   [IndexWriteSettings.BUILD] is for a new database built in one go.
		 */
		fun createSqliteIndex(
			context: Context,
			dbName: String,
			indexName: String,
			lifetime: IndexSessionLifetime? = null,
			contentIdentity: Boolean = false,
			writeSettings: IndexWriteSettings = IndexWriteSettings.BULK,
		): JvmSymbolIndex {
			val cache =
				SQLiteIndex(
					descriptor = JvmSymbolDescriptor,
					context = context,
					dbName = dbName,
					formatVersion = FORMAT_VERSION,
					name = indexName,
					writeSettings = writeSettings,
					lifetime = lifetime,
					contentIdentity = contentIdentity,
				)

			val indexer = BackgroundIndexer(cache)
			return JvmSymbolIndex(cache, indexer)
		}
	}

	/**
	 * Index a single source. The [provider] returns a [Flow] that is
	 * collected on [Dispatchers.IO] and inserted in batches through
	 * [Index.insertAll], or [Index.insertSource] when a [fingerprint] is given.
	 *
	 * If [skipIfExists] is true and the source is already indexed (with the
	 * same [fingerprint], when one is given), this is a no-op.
	 *
	 * @param sourceId     Identifies the source.
	 * @param skipIfExists Skip if already indexed.
	 * @param fingerprint  Identifies the source's current content, or `null` to not track it.
	 * @param provider     Lambda returning a [Flow] of entries. Resources the flow opens
	 *                     (e.g. a JAR) are released when collection completes, fails or is
	 *                     cancelled, so Flow operators such as `.filter {}` are safe.
	 * @param importer     Writes the source from prebuilt rows instead, falling back to [provider] if it fails.
	 * @return The launched job, or the already-running job for the same fingerprint if one exists.
	 * @see BackgroundIndexer.indexSource
	 */
	fun indexSource(
		sourceId: String,
		skipIfExists: Boolean = true,
		fingerprint: String? = null,
		importer: (suspend (sourceId: String) -> Int)? = null,
		provider: (sourceId: String) -> Flow<JvmSymbol>,
	): Job = indexer.indexSource(sourceId, skipIfExists, fingerprint, importer, provider)

	/**
	 * Replaces [sourceId]'s rows with those exported to [file] (ADFA-7441); see [SQLiteIndex.importSource].
	 * Returns the number of rows, and throws [UnsupportedOperationException] unless the backing index is SQLite.
	 */
	suspend fun importSource(
		sourceId: String,
		fingerprint: String,
		file: File,
		onRows: ((Int) -> Unit)? = null,
	): Int {
		val sqlite = backing as? SQLiteIndex<*> ?: throw UnsupportedOperationException("Only a SQLite index imports")
		return sqlite.importSource(sourceId, fingerprint, file, onRows)
	}

	/** See [SQLiteIndex.createTableIndexes]; throws [UnsupportedOperationException] unless the backing index is SQLite. */
	suspend fun createTableIndexes() = sqlite().createTableIndexes()

	/** See [SQLiteIndex.setPinned]; throws [UnsupportedOperationException] unless the backing index is SQLite. */
	suspend fun setPinned(
		identity: String,
		bundle: Int,
	) = sqlite().setPinned(identity, bundle)

	/** See [SQLiteIndex.updatePins]; throws [UnsupportedOperationException] unless the backing index is SQLite. */
	suspend fun updatePins(
		bundle: Int,
		shipped: Set<String>,
	) = sqlite().updatePins(bundle, shipped)

	private fun sqlite(): SQLiteIndex<*> = backing as? SQLiteIndex<*> ?: throw UnsupportedOperationException("Not a SQLite index")

	/** Returns the fingerprint [sourceId] was last indexed with, or `null` if it has none. */
	suspend fun sourceFingerprint(sourceId: String): String? = backing.sourceFingerprint(sourceId)

	/** Returns every source's last-indexed fingerprint, keyed by source id. */
	suspend fun sourceFingerprints(): Map<String, String> = backing.sourceFingerprints()

	/** The backing index's content-addressed view, or null when its sources are paths. */
	val contentSources: ContentAddressedSources?
		get() = (backing as? ContentAddressedSources)?.takeIf { it.isContentAddressed }

	/** Optimizes the backing index now, which also truncates its write-ahead log; see [optimizeAfter]. */
	suspend fun optimize() = backing.optimize()

	/**
	 * Find symbols matching the given prefix.
	 *
	 * @param prefix The prefix to search for.
	 * @param limit The result limit.
	 * @param kinds When non-null, only symbols of these kinds, filtered in the query so that the
	 * limit is not spent on rows the caller would discard.
	 * @param topLevelOnly Whether to leave out symbols declared inside a class.
	 * @see query
	 */
	fun findByPrefix(
		prefix: String,
		limit: Int = 200,
		kinds: Set<JvmSymbolKind>? = null,
		topLevelOnly: Boolean = false,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				prefix(KEY_NAME, prefix)
				if (kinds != null) anyOf(KEY_KIND, kinds.map { it.name })
				if (topLevelOnly) notExists(KEY_CONTAINING_CLASS)
				this.limit = limit
			},
		)

	/**
	 * Find symbols having the given [receiver type][receiverTypeFqName].
	 */
	fun findExtensionsFor(
		receiverTypeFqName: String,
		namePrefix: String = "",
		limit: Int = 200,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_RECEIVER_TYPE, receiverTypeFqName)
				if (namePrefix.isNotEmpty()) prefix(KEY_NAME, namePrefix)
				this.limit = limit
			},
		)

	/**
	 * Top-level callables declared in [packageName].
	 *
	 * The kind and top-level conditions are part of the query rather than a filter over its result:
	 * a package holds far more members than top-level callables, so filtering afterwards meant
	 * fetching every symbol in the package to keep a handful. Top-level is expressible because the
	 * descriptor stores a null containing class for it.
	 */
	fun findTopLevelCallablesInPackage(
		packageName: String,
		namePrefix: String = "",
		limit: Int = 200,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_PACKAGE, packageName)
				anyOf(KEY_KIND, CALLABLE_KIND_NAMES)
				notExists(KEY_CONTAINING_CLASS)
				if (namePrefix.isNotEmpty()) prefix(KEY_NAME, namePrefix)
				this.limit = limit
			},
		)

	/** Classifiers declared in [packageName], filtered by kind in the query for the same reason. */
	fun findClassifiersInPackage(
		packageName: String,
		namePrefix: String = "",
		limit: Int = 200,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_PACKAGE, packageName)
				anyOf(KEY_KIND, CLASSIFIER_KIND_NAMES)
				if (namePrefix.isNotEmpty()) prefix(KEY_NAME, namePrefix)
				this.limit = limit
			},
		)

	fun findMembersOf(
		classFqName: String,
		namePrefix: String = "",
		limit: Int = 200,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_CONTAINING_CLASS, classFqName)
				if (namePrefix.isNotEmpty()) prefix(KEY_NAME, namePrefix)
				this.limit = limit
			},
		)

	/**
	 * Symbols whose simple name is exactly [name], optionally restricted to [kinds].
	 *
	 * Restricting by kind matters more than it looks: without it an exact-name lookup still returns
	 * every method and field sharing that name, and a caller wanting only classifiers pays for all
	 * of them. [topLevelOnly] likewise leaves out symbols declared inside a class.
	 */
	fun findBySimpleName(
		name: String,
		limit: Int = 200,
		kinds: Set<JvmSymbolKind>? = null,
		topLevelOnly: Boolean = false,
	) = query(
		indexQuery {
			eq(KEY_NAME, name)
			if (kinds != null) anyOf(KEY_KIND, kinds.map { it.name })
			if (topLevelOnly) notExists(KEY_CONTAINING_CLASS)
			this.limit = limit
		},
	)

	/**
	 * Completion candidates of [candidate]'s kind whose name starts with [prefix], ignoring case; in name
	 * order from a SQLite-backed index, served by its partial (completion, name) index.
	 */
	fun findCompletionCandidatesByPrefix(
		prefix: String,
		candidate: CompletionCandidate,
		limit: Int,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_COMPLETION, candidate.name)
				prefix(KEY_NAME, prefix)
				this.limit = limit
			},
		)

	/** Completion candidates of [candidate]'s kind named exactly [name]; see [findCompletionCandidatesByPrefix]. */
	fun findCompletionCandidatesNamed(
		name: String,
		candidate: CompletionCandidate,
		limit: Int,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				eq(KEY_COMPLETION, candidate.name)
				eq(KEY_NAME, name)
				this.limit = limit
			},
		)

	/**
	 * Top-level classes named exactly [simpleName] in any of [sourceIds], up to [limit].
	 *
	 * A top-level class is one with a class file of its own (a [file facade][JvmSymbolKind.FILE_FACADE]
	 * included, a type alias not) and no containing class, of any visibility. `sourceIds` follows
	 * [IndexQuery.sourceIds][org.appdevforall.codeonthego.indexing.api.IndexQuery.sourceIds] and is
	 * further narrowed to the active sources. The default [limit] of 0 is unbounded, which is safe
	 * here because the result is at most the number of classes sharing one simple name.
	 */
	fun findTopLevelClassesNamed(
		simpleName: String,
		sourceIds: Collection<String>?,
		limit: Int = 0,
	): Sequence<JvmSymbol> = findTopLevelClasses(sourceIds, limit) { eq(KEY_NAME, simpleName) }

	/**
	 * Top-level classes whose simple name starts with [prefix], ignoring case, in any of [sourceIds].
	 *
	 * Top-level and [sourceIds] are as in [findTopLevelClassesNamed]. There is no default [limit]: a
	 * short prefix matches a large share of the classpath, so the caller must choose one.
	 */
	fun findTopLevelClassesByPrefix(
		prefix: String,
		sourceIds: Collection<String>?,
		limit: Int,
	): Sequence<JvmSymbol> = findTopLevelClasses(sourceIds, limit) { prefix(KEY_NAME, prefix) }

	/**
	 * Top-level classes declared directly in [packageName] in any of [sourceIds], up to [limit].
	 *
	 * Top-level and [sourceIds] are as in [findTopLevelClassesNamed]. The default [limit] of 0 is
	 * unbounded, which is safe here because the result is at most the number of classes in one
	 * package.
	 */
	fun findTopLevelClassesInPackage(
		packageName: String,
		sourceIds: Collection<String>?,
		limit: Int = 0,
	): Sequence<JvmSymbol> = findTopLevelClasses(sourceIds, limit) { eq(KEY_PACKAGE, packageName) }

	/**
	 * Returns whether any of [sourceIds] has a top-level class named [simpleName] declared directly
	 * in [packageName] (`""` for the default package).
	 *
	 * Top-level and [sourceIds] are as in [findTopLevelClassesNamed].
	 */
	fun containsTopLevelClass(
		packageName: String,
		simpleName: String,
		sourceIds: Collection<String>?,
	): Boolean =
		findTopLevelClasses(sourceIds, limit = 1) {
			eq(KEY_PACKAGE, packageName)
			eq(KEY_NAME, simpleName)
		}.any()

	private inline fun findTopLevelClasses(
		sourceIds: Collection<String>?,
		limit: Int,
		crossinline match: IndexQueryBuilder.() -> Unit,
	): Sequence<JvmSymbol> =
		query(
			indexQuery {
				match()
				anyOf(KEY_KIND, JVM_CLASS_KIND_NAMES)
				notExists(KEY_CONTAINING_CLASS)
				this.sourceIds = sourceIds
				this.limit = limit
			},
		)

	suspend fun findByKey(key: String): JvmSymbol? = get(key)

	fun allPackages(): Sequence<String> = distinctValues(KEY_PACKAGE)

	suspend fun awaitIndexing() = indexer.awaitAll()

	/**
	 * Optimizes the backing index once every job in [jobs] has finished, or does nothing if [jobs]
	 * is empty.
	 *
	 * Whoever submits a pass of sources calls this with the jobs it submitted, because only it knows
	 * when the pass is over: the indexer can sit idle between two submissions while the submitter
	 * works out what to submit next, so an idle indexer is not a finished pass.
	 */
	suspend fun optimizeAfter(jobs: Collection<Job>) {
		if (jobs.isEmpty()) return
		jobs.joinAll()
		backing.optimize()
	}

	/** Whether the backing index still serves reads and writes. */
	val isOpen: Boolean
		get() = backing.isOpen

	override fun close() {
		indexer.close()
		super.close()
	}
}
