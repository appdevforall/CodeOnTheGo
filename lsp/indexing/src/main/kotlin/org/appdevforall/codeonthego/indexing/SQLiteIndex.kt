package org.appdevforall.codeonthego.indexing

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDoneException
import android.database.sqlite.SQLiteException
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.indexing.api.CompositeIndex
import org.appdevforall.codeonthego.indexing.api.ContentAddressedSources
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.PackageTree
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.PathRecord
import org.appdevforall.codeonthego.indexing.api.packageWithAncestors
import org.appdevforall.codeonthego.indexing.api.parentPackage
import org.appdevforall.codeonthego.indexing.api.requireDeclaredFields
import org.appdevforall.codeonthego.sqlite.CoGoSQLite
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.collections.iterator

/**
 * An [Index] backed by SQLite via AndroidX.
 *
 * Creates its tables from the [IndexDescriptor]:
 * ```
 * CREATE TABLE IF NOT EXISTS {name}_sources (
 *     _sid INTEGER PRIMARY KEY AUTOINCREMENT,
 *     _source_id TEXT NOT NULL UNIQUE,
 *     _fingerprint TEXT,           -- NULL until an insertSource pass completes
 *     _last_used INTEGER NOT NULL DEFAULT 0,  -- when a pass last linked a path to it (content identity)
 *     _pinned INTEGER NOT NULL DEFAULT 0      -- 0, or the shipped bundle that pinned it (ADFA-7441)
 * );
 * CREATE TABLE IF NOT EXISTS {name} (
 *     _key TEXT NOT NULL,      -- without the key prefix, see [IndexDescriptor.keyPrefixField]
 *     _khash INTEGER NOT NULL, -- [keyHash] of the whole key
 *     _sid INTEGER NOT NULL,
 *     f_{field1} TEXT,
 *     f_{field2} TEXT,
 *     ...
 *     _payload BLOB NOT NULL,
 *     _gen INTEGER NOT NULL DEFAULT 0,
 *     PRIMARY KEY (_sid, _khash)
 * );
 * ```
 *
 * Rows and SQL indexes hold a source's `_sid`, not its source id; a [SourceMap] in memory converts
 * between the two, so queries need no join. A row is identified by its source and key together, so
 * the same key (a class present in two JARs, say) has one row per source. The primary key leads with
 * `_sid`, which serves source-scoped reads and bulk removal.
 *
 * With `contentIdentity` (the JAR indexes) a source's `_source_id` is the identity of its content, and
 * `{name}_paths` maps each path to the `_sid` it shows; several paths may share one. [sourceMap] then
 * holds those paths, and a row is reported once under each path it was asked through. See [ContentAddressedSources].
 * In that mode `containsSource`, `query`, `distinctValues`, `subpackages` and `containsPackage` take
 * paths; `sourceFingerprint(s)`, `insertSource` and `removeBySource(s)` take identities, so
 * `removeBySources(listOf(path))` deletes nothing.
 *
 * `_gen` is the [insertSource] pass that wrote the row. Re-indexing a source overwrites its rows in
 * place and only then deletes the ones the pass did not write, so a reader never finds the source
 * missing or half-loaded while it is re-indexed: it sees the old rows, the new ones, or both.
 *
 * SQL indexes are created on:
 * - `(_khash, _sid)` (for key lookups), unless the descriptor turns off [IndexDescriptor.keyLookups]
 * - Each selective `f_{field}` that is not prefix-searchable (partial if the field is sparse)
 * - Each prefix-searchable `f_{field} COLLATE NOCASE` (for prefix and exact matches; an exact match then checks `f_{field}`)
 * - Each of [IndexDescriptor.compositeIndexes]; a field that leads one gets none of the above
 *
 * A coded field's column is INTEGER and holds the code its [IndexField] gives each value.
 *
 * An [interned][IndexField.interned] field's column is INTEGER too and holds the `id` of its value in
 * `{name}_strings (id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE)`. A value keeps its `id` until
 * [clear]; removing a source leaves its values behind, as they are few and likely to come back.
 *
 * The [PackageTree] lives in a second table, filled from [IndexDescriptor.packageOf]:
 * ```
 * CREATE TABLE IF NOT EXISTS {name}_packages (
 *     _sid INTEGER NOT NULL,
 *     name TEXT NOT NULL,     -- full dotted name
 *     parent TEXT NOT NULL,   -- '' for a root package
 *     _gen INTEGER NOT NULL DEFAULT 0,
 *     PRIMARY KEY (_sid, name)
 * ) WITHOUT ROWID;
 * ```
 * with an index on `(parent, _sid)`, which serves both lookups. A batch writes its entries'
 * packages and their ancestors in the same transaction as the entries, and removing a source
 * removes its packages in the same transaction as its entries. A package row is only removed with
 * its source or by an [insertSource] pass that no longer has it, so replacing a single entry with
 * one in another package leaves the old package in place.
 *
 * When a query has a selective predicate (a key, a prefix, or a match on a
 * [selective][org.appdevforall.codeonthego.indexing.api.IndexField.selective] field), its source
 * scope and its other terms only filter rows and never choose the index. [optimize] collects the
 * planner statistics for everything else.
 *
 * Databases open through [CoGoSQLite], our own SQLite build (ADFA-7451), never the phone's.
 *
 * File-backed databases use WAL journal mode: a commit appends to the write-ahead log instead
 * of writing a rollback journal and the main file. In-memory databases have no journal to set.
 * Inserts are batched inside transactions for throughput, through one compiled statement, and
 * [IndexWriteSettings] sets the batch size, the scan's read-ahead and the writing connection's
 * checkpoint interval and cache.
 *
 * Secure delete is off on the writing connection of every index database (ADFA-7448). Where it is
 * on, which is the default in an SQLite compiled with `SQLITE_SECURE_DELETE`, every page that a
 * delete, a re-index of a source or a dropped table frees is overwritten with zeros, which costs
 * writes.
 *
 * [query] and [distinctValues] eagerly collect results and return a
 * [Sequence] backed by a list. The cursor is always closed before
 * returning; callers are responsible for running on an appropriate
 * thread (typically [Dispatchers.IO] via the suspend insert paths).
 *
 * @param T The indexed entry type.
 * @param descriptor Defines fields and serialization.
 * @param context Android context (for database file location).
 * @param dbName Database file name. Pass `null` to create an in-memory database
 *               that is discarded when closed. Different index types can share
 *               a database (each gets its own table) or use separate files.
 * @param formatVersion Version of the stored format: the schema and whatever produced the rows.
 *               It belongs to the database file, so opening a file stored at any other version
 *               discards every table in it; each index sharing the file recreates its own table
 *               when it opens. Indexes sharing a file must therefore pass the same version.
 * @param writeSettings Batch size, read-ahead and the writing connection's settings.
 * @param sourceIdChunkSize Max number of `_sid` placeholders per source-scoped statement.
 *               See [SOURCE_ID_CHUNK_SIZE].
 * @param lifetime The project session owning this index; once it has ended, use after close is
 *               expected and logged at DEBUG instead of ERROR.
 * @param contentIdentity Whether a source's `_source_id` is the identity of its content, reached
 *               through `{name}_paths`, which maps each path to the `_sid` it shows. The JAR indexes
 *               pass true; several paths may then share one source.
 */
class SQLiteIndex<T : Indexable>(
	override val descriptor: IndexDescriptor<T>,
	private val context: Context,
	dbName: String?,
	private val formatVersion: Int,
	override val name: String = "sqlite:${descriptor.name}",
	private val writeSettings: IndexWriteSettings = IndexWriteSettings(),
	@param:VisibleForTesting internal val sourceIdChunkSize: Int = SOURCE_ID_CHUNK_SIZE,
	private val lifetime: IndexSessionLifetime? = null,
	private val contentIdentity: Boolean = false,
) : Index<T>,
	PackageTree,
	ContentAddressedSources {
	companion object {
		private val log = LoggerFactory.getLogger(SQLiteIndex::class.java)

		/**
		 * SQLite's `INSERT OR REPLACE`, as `SQLiteDatabase.CONFLICT_REPLACE` (5) in Android's and
		 * requery's alike. Spelled out so this code names neither class.
		 */
		private const val CONFLICT_REPLACE = 5

		/**
		 * Max number of `_source_id` placeholders per batched DELETE.
		 * Kept well under SQLite's default 999 bound-parameter limit.
		 */
		private const val DELETE_CHUNK_SIZE = 900

		/** Interned values whose `id` stays cached between write transactions: android.jar has about 6,400. */
		private const val INTERNED_CACHE_LIMIT = 20_000

		/** Lowercases ASCII letters only, as SQLite's NOCASE collation compares them; see [prefixColumns]. */
		internal fun asciiLowercase(value: String): String {
			if (value.none { it in 'A'..'Z' }) return value
			return String(CharArray(value.length) { i -> value[i].let { c -> if (c in 'A'..'Z') c + 32 else c } })
		}

		/** Marks a stored key kept whole although its row has a key prefix; see [storedKey]. */
		private const val WHOLE_KEY = "\u0001"

		/** The tables of an [exportSource] file. */
		private const val EXPORT_META = "meta"
		private const val EXPORT_ROWS = "rows"
		private const val EXPORT_STRINGS = "strings"
		private const val EXPORT_PACKAGES = "packages"

		/** SQLite's `INSERT OR ABORT`, numbered as [CONFLICT_REPLACE] is. */
		private const val CONFLICT_ABORT = 2

		/** Deletes the database [file] with its journal, WAL and shared-memory files, if they exist. */
		fun deleteDatabaseFiles(file: File) {
			for (suffix in listOf("", "-journal", "-wal", "-shm")) File(file.path + suffix).delete()
		}

		/**
		 * The 64-bit hash `_khash` holds: FNV-1a over the key's UTF-16 units, then MurmurHash3's
		 * finalizer to spread the bits. It is stored, and ADFA-7441 ships databases built on another
		 * machine, so changing it needs a new format version.
		 *
		 * Two keys of one source with the same hash would share a primary key, and the later row
		 * would replace the earlier one. For a source of 100,000 keys the chance is about 3 in 10^10.
		 */
		internal fun keyHash(key: String): Long {
			var h = -0x340d631b7bdddcdbL // FNV-1a offset basis 0xcbf29ce484222325
			for (c in key) {
				h = (h xor c.code.toLong()) * 0x100000001b3L
			}
			h = h xor (h ushr 33)
			h *= -0xae502812aa7333L // 0xff51afd7ed558ccd
			h = h xor (h ushr 33)
			h *= -0x3b314601e57a13adL // 0xc4ceb9fe1a85ec53
			return h xor (h ushr 33)
		}

		/**
		 * Rows [dropDetachedChunk] deletes per table per transaction by default. A query waits behind each
		 * chunk's transaction, and a chunk costs more the more rows it deletes, since each row also leaves
		 * every secondary index. On a Galaxy J7, 2000 rows took up to 266 ms in the generated index; 500
		 * aims at 100 ms.
		 */
		const val PRUNE_CHUNK_SIZE = 500

		/** The `_source_id` prefix of a detached source; no content or path identity starts with it. */
		private const val PRUNED_PREFIX = "~pruned:"

		/**
		 * Default max number of `_sid` placeholders per source-scoped statement (see
		 * [sourceIdChunkSize]), under the same bound-parameter limit as [DELETE_CHUNK_SIZE]. A scoped
		 * query runs one statement per chunk; chunks are disjoint on `_sid`, so no row can be
		 * returned by two of them.
		 *
		 * The gap between 900 and SQLite's 999 limit is headroom for the statement's other bound
		 * parameters -- each `anyOf` or exact-match value adds one placeholder, two on a prefix-searchable
		 * field, on top of the chunk's own. When a query's other parameters don't fit in that gap,
		 * [sidChunks] shrinks its chunks so each statement stays within [MAX_BOUND_PARAMETERS].
		 */
		private const val SOURCE_ID_CHUNK_SIZE = 900

		/** SQLite's default bound-parameter limit before 3.32; Android 9 ships SQLite 3.22. */
		private const val MAX_BOUND_PARAMETERS = 999

		/** Rows [optimize] samples per SQL index, which bounds its cost on a large table. */
		private const val ANALYSIS_LIMIT = 1000

		/** The first SQLite version with `PRAGMA analysis_limit`. */
		private val ANALYSIS_LIMIT_SINCE = listOf(3, 32, 0)

		/**
		 * Whether SQLite [version] (as `sqlite_version()` reports it, e.g. `3.32.2`) supports
		 * `PRAGMA analysis_limit`. Compares the numeric components, so `3.9` is older than `3.32`;
		 * a version that does not parse counts as unsupported.
		 */
		@VisibleForTesting
		internal fun supportsAnalysisLimit(version: String): Boolean {
			val parts = version.split('.').map { it.toIntOrNull() ?: return false }
			for (i in ANALYSIS_LIMIT_SINCE.indices) {
				val part = parts.getOrElse(i) { 0 }
				if (part != ANALYSIS_LIMIT_SINCE[i]) {
					return part > ANALYSIS_LIMIT_SINCE[i]
				}
			}
			return true
		}

		/** Every table in a database except SQLite's and Android's own bookkeeping tables. */
		private const val USER_TABLES_QUERY =
			"SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata'"
	}

	private val tableName = descriptor.name.replace(Regex("[^a-zA-Z0-9_]"), "_")

	/** One row per source: its `_sid`, its source id and, once a pass completes, its fingerprint. */
	private val sourcesTableName = "${tableName}_sources"

	/**
	 * Content-identity mode only: each path, the `_sid` it shows and the stat that identity was read at,
	 * and the `_sid` (with its stat) it moves to once that source's pass completes.
	 */
	private val pathsTableName = "${tableName}_paths"

	/** One row per package per source, see [PackageTree]. */
	private val packagesTableName = "${tableName}_packages"

	/** Each value of an interned field, once; see [IndexField.interned]. */
	private val stringsTableName = "${tableName}_strings"

	/** Field column names: `f_{fieldName}`. */
	private val fieldColumns =
		descriptor.fields.associate { field ->
			field.name to "f_${field.name}"
		}

	/**
	 * For each prefix-searchable field, the case-insensitive form its SQL index holds and its queries
	 * compare (ADFA-7485: the table stores no lowercased copy). NOCASE folds ASCII letters only, the same
	 * on every SQLite build and in every locale, so a prebuilt index agrees with the phone's queries; ICU's
	 * `lower()` would not, since it follows the locale (Turkish lowers `I` to `ı`). A query binds its
	 * value through [asciiLowercase]; a non-ASCII letter then matches only in its own case.
	 */
	private val prefixColumns =
		descriptor.fields
			.filter { it.prefixSearchable }
			.associate { it.name to "f_${it.name} COLLATE NOCASE" }

	/** The field [IndexDescriptor.keyPrefixField] names, if any; it is restored, so each row can rebuild its key. */
	private val keyPrefixField: String? =
		descriptor.keyPrefixField?.also { field ->
			require(field in descriptor.restoredFields) { "Key prefix field $field must be restored" }
		}

	/** Fields whose value matches may choose the SQL index a query is served by. */
	private val selectiveFields =
		descriptor.fields
			.filter { it.selective }
			.mapTo(HashSet()) { it.name }

	/** Coded fields and their codes; see [IndexField.codes]. */
	private val codedFields: Map<String, Map<String, Int>> =
		descriptor.fields.filter { it.codes != null }.associate { field ->
			val codes = checkNotNull(field.codes)
			require(!field.prefixSearchable) { "Coded field ${field.name} cannot be prefix-searchable" }
			require(codes.values.toSet().size == codes.size) { "Coded field ${field.name} repeats a code" }
			field.name to codes
		}

	/** Fields stored as the `id` of their value in [stringsTableName]; see [IndexField.interned]. */
	private val internedFields: Set<String> =
		descriptor.fields.filter { it.interned }.mapTo(HashSet()) { field ->
			require(!field.prefixSearchable) { "Interned field ${field.name} cannot be prefix-searchable" }
			require(field.codes == null) { "Interned field ${field.name} cannot be coded" }
			field.name
		}

	/**
	 * The `id` of values interned by committed transactions; emptied by [clear] and when it grows past
	 * [INTERNED_CACHE_LIMIT]. It assumes this instance is the only writer of its table, as for the rows.
	 */
	private val committedIds = HashMap<String, Long>()

	/** The `id` of values interned by the current write transaction, kept only if it commits. */
	private val pendingIds = HashMap<String, Long>()

	/** Looks up and adds interned values; compiled on first use, used and closed only under [mutex]. */
	private var internedSelect: SupportSQLiteStatement? = null
	private var internedInsert: SupportSQLiteStatement? = null

	/** Fields that lead a composite index, which serves them instead of a single-column index. */
	private val compositeLeaders: Set<String> =
		HashSet<String>().also { leaders ->
			val seen = HashSet<List<String>>()
			for (index in descriptor.compositeIndexes) {
				val label = "Composite index ${index.fields} of ${descriptor.name}"
				require(index.fields.size >= 2) { "$label needs two fields or more" }
				require(index.fields.all { it in fieldColumns }) { "$label is on undeclared fields" }
				require(index.partialOn == null || index.partialOn in index.fields) {
					"$label is partial on ${index.partialOn}, which it does not hold"
				}
				val leader = index.fields.first()
				// The leader loses its single-column index, so the composite must cover every row that index served.
				require(index.partialOn == null || index.partialOn == leader) {
					"$label is partial on ${index.partialOn}, which is not its leader $leader"
				}
				// A non-selective leader is marked filter-only by a prefix query, which then cannot use the composite.
				require(descriptor.fields.first { it.name == leader }.selective) {
					"$label leads with the non-selective field $leader"
				}
				// The index name leaves out partialOn, so two with the same fields would merge.
				require(seen.add(index.fields)) { "$label is declared twice" }
				leaders.add(leader)
			}
			// CREATE INDEX IF NOT EXISTS silently skips an index whose generated name is already taken.
			// Only indexes that are created count, so a leader's suppressed field index does not.
			val names = HashSet<String>()
			for (field in descriptor.fields) {
				if (!hasFieldIndex(field) || field.name in leaders) continue
				// A NOCASE field's index ends in _lower, so a field named x_lower would take x's name.
				require(names.add(sqlNameKey(fieldIndexName(field.name)))) {
					"Field ${field.name} of ${descriptor.name} has the same index name as another field"
				}
			}
			for (index in descriptor.compositeIndexes) {
				require(names.add(sqlNameKey(compositeIndexName(index)))) {
					"Composite index ${index.fields} of ${descriptor.name} has the same name as another index"
				}
			}
		}

	/** For each coded field, the value each stored code stands for. */
	private val decodedFields: Map<String, Map<Long, String>> =
		codedFields.mapValues { (_, codes) -> codes.entries.associate { (value, code) -> code.toLong() to value } }

	/** Fields read back with each row and passed to [IndexDescriptor.deserialize]; see [readRows]. */
	private val restoredFields =
		descriptor.restoredFields.onEach {
			require(it in fieldColumns) { "Restored field $it must be declared" }
		}

	/** The columns [query] reads: the source number, the key, the restored fields, the payload. */
	private val rowColumns =
		(listOf("_sid", "_key") + restoredFields.map(::valueColumn) + "_payload").joinToString(", ")

	/** The row insert, with a placeholder per column in the order [insertRowLocked] binds them. */
	private val insertSql =
		buildList {
			add("_key")
			add("_khash")
			add("_sid")
			for (field in descriptor.fields) {
				add(fieldColumns.getValue(field.name))
			}
			add("_payload")
			add("_gen")
		}.let { cols -> "INSERT OR REPLACE INTO $tableName (${cols.joinToString(", ")}) VALUES (${placeholders(cols.size)})" }

	/** [insertSql], compiled on first use and reused for every row; used and closed only under [mutex]. */
	private var insertStatement: SupportSQLiteStatement? = null

	private val mutex = Mutex()

	/**
	 * Path to `_sid`: for every sources row, or in content-identity mode for every row of the paths table
	 * (what each path shows, not what it waits for). Read and changed only under [mutex].
	 */
	private val sourceMap = SourceMap()

	@Volatile private var closed = false
	override val isOpen: Boolean
		get() = !closed

	private var useAfterCloseReported = false
	private val db: SupportSQLiteDatabase

	init {
		val config =
			SupportSQLiteOpenHelper.Configuration
				.builder(context)
				.name(dbName)
				.callback(
					object : SupportSQLiteOpenHelper.Callback(formatVersion) {
						override fun onConfigure(db: SupportSQLiteDatabase) {
							configureConnection(db)
						}

						override fun onCreate(db: SupportSQLiteDatabase) {
							createTable(db)
						}

						override fun onUpgrade(
							db: SupportSQLiteDatabase,
							oldVersion: Int,
							newVersion: Int,
						) {
							rebuild(db)
						}

						override fun onDowngrade(
							db: SupportSQLiteDatabase,
							oldVersion: Int,
							newVersion: Int,
						) {
							rebuild(db)
						}
					},
				).build()

		val helper = openHelperFactory().create(config)
		// androidx disables WAL unless asked, and it only takes effect if set before the first open.
		helper.setWriteAheadLoggingEnabled(writeSettings.writeAheadLog)
		db = helper.writableDatabase
		checkSecureDeleteOff()

		// Ensure table exists (for shared databases)
		createTable(db)
		reloadSourceMapLocked()
	}

	override fun query(query: IndexQuery): Sequence<T> =
		runBlocking {
			ifOpen("query", emptySequence()) {
				val scope = resolveScope(query.sourceId, query.sourceIds)
				val limit = effectiveLimit(query)
				if (query.key != null) {
					// `_sid` order is insertion order, so a key's rows are sorted here: a limited key
					// lookup must return the smallest source id (see Index.get).
					val rows = ArrayList<StoredRow>()
					for (chunk in queryChunks(query, scope)) {
						val (sql, args) = buildSelectQuery(query, chunk, Int.MAX_VALUE)
						db.query(sql, args.toTypedArray()).use {
							while (it.moveToNext()) rows.addAll(readRows(it, scope))
						}
					}
					return@ifOpen rows
						.filter { it.key == query.key }
						.sortedBy { it.sourceId }
						.take(limit)
						.map { decode(it) }
						.asSequence()
				}
				val results = mutableListOf<T>()
				for (chunk in queryChunks(query, scope)) {
					if (results.size >= limit) {
						break
					}

					val (sql, args) = buildSelectQuery(query, chunk, limit - results.size)
					db.query(sql, args.toTypedArray()).use {
						while (it.moveToNext()) {
							for (row in readRows(it, scope)) {
								if (results.size >= limit) break
								results.add(decode(row))
							}
						}
					}
				}
				results.asSequence()
			}
		}

	override suspend fun get(key: String): T? =
		withContext(Dispatchers.IO) {
			// Through query, which sorts by source id; outside ifOpen, as the mutex is not reentrant.
			query(IndexQuery.byKey(key)).firstOrNull()
		}

	override suspend fun containsSource(sourceId: String): Boolean =
		withContext(Dispatchers.IO) {
			ifOpen("containsSource", false) {
				val sid = sourceMap.sidOf(sourceId) ?: return@ifOpen false
				db.query("SELECT 1 FROM $tableName WHERE _sid = ? LIMIT 1", arrayOf<Any>(sid)).use { it.moveToFirst() }
			}
		}

	override fun distinctValues(
		fieldName: String,
		query: IndexQuery,
	): Sequence<String> {
		// A key's text is checked only after decoding (two keys may share a hash), which this does not do.
		require(query.key == null) { "distinctValues does not filter by key" }
		return runBlocking {
			ifOpen("distinctValues", emptySequence()) {
				val col =
					fieldColumns[fieldName]
						?: throw IllegalArgumentException("Unknown field: $fieldName")
				val limit = effectiveLimit(query)

				/*
				 * Deduplicated here as well as in SQL: DISTINCT only applies within one statement, and
				 * chunked source ids mean one statement per chunk. The same package name legitimately
				 * appears in many JARs, so without this the caller would see it once per chunk.
				 *
				 * Each chunk is queried with the full limit, not the remaining budget: a value already
				 * seen in an earlier chunk does not free up SQL-side room in a later one, since a
				 * chunk-local `LIMIT` counts rows before dedup -- a value repeating across chunks would
				 * otherwise starve a later chunk's still-unseen values out of a shrinking budget. The
				 * overall cap is enforced separately, while collecting a chunk's rows: a chunk queried
				 * with the full limit can itself hold more distinct new values than remain in the budget.
				 */
				val values = LinkedHashSet<String>()
				val decoded = decodedFields[fieldName]
				val scope = resolveScope(query.sourceId, query.sourceIds)
				for (chunk in queryChunks(query, scope)) {
					if (values.size >= limit) {
						break
					}

					val (sql, args) = buildDistinctQuery(col, query, chunk, limit)
					db.query(sql, args.toTypedArray()).use {
						while (it.moveToNext() && values.size < limit) {
							val value = if (decoded != null) decoded[it.getLong(0)] else it.getString(0)
							if (value != null) values.add(value)
						}
					}
				}
				values.asSequence()
			}
		}
	}

	override suspend fun insertAll(entries: Sequence<T>) = insertBatched(entries.asFlow(), pass = null)

	/**
	 * Replaces [sourceId]'s rows with [entries] without ever removing the source from view.
	 *
	 * Its sources row is created if needed and its fingerprint cleared first, then each batch overwrites
	 * rows in place under a new generation, and the last transaction deletes the rows and packages of
	 * older generations and records [fingerprint]. A pass that fails or is cancelled part-way leaves the
	 * old rows mixed with the new and no fingerprint, so the next pass re-indexes the source.
	 */
	override suspend fun insertSource(
		sourceId: String,
		fingerprint: String,
		entries: Flow<T>,
	) = withContext(Dispatchers.IO) {
		val pass = ifOpen("insertSource", null) { beginPassLocked(sourceId, fingerprint) } ?: return@withContext
		insertBatched(entries, pass)
	}

	/**
	 * Writes the rows and packages of [sourceId], which must be completely indexed, to [file], a new
	 * SQLite file that [importSource] reads (ADFA-7441). It holds what a pass would write except what the
	 * importing index derives: no `_khash`, `_sid` or `_gen` column and no SQL index. Interned values go
	 * into the file's own `strings` table, and rows are ordered by key hash, so an import fills the primary
	 * key in order. A `meta` table records the table name, [formatVersion] and the columns, which
	 * [importSource] checks. An existing [file] is replaced. Returns the number of rows written.
	 */
	suspend fun exportSource(
		sourceId: String,
		file: File,
	): Int =
		withContext(Dispatchers.IO) {
			ifOpen("exportSource", 0) {
				val sql = "SELECT _sid FROM $sourcesTableName WHERE _source_id = ? AND _fingerprint IS NOT NULL"
				val sid =
					db.query(sql, arrayOf(sourceId)).use {
						require(it.moveToFirst()) { "Source $sourceId is not completely indexed" }
						it.getLong(0)
					}
				deleteDatabaseFiles(file)
				openFile(file).use { helper ->
					val out = helper.writableDatabase
					out.beginTransaction()
					val rows =
						try {
							writeExportLocked(out, sid).also { out.setTransactionSuccessful() }
						} finally {
							out.endTransaction()
						}
					out.execSQL("VACUUM")
					rows
				}
			}
		}

	/**
	 * Opens [file] through the same SQLite as the index, so an export or import file is never open in a
	 * second SQLite build. The file has no schema version, so the helper's callbacks do nothing.
	 */
	private fun openFile(file: File): SupportSQLiteOpenHelper =
		openHelperFactory().create(
			SupportSQLiteOpenHelper.Configuration
				.builder(context)
				.name(file.absolutePath)
				.callback(
					object : SupportSQLiteOpenHelper.Callback(1) {
						override fun onCreate(db: SupportSQLiteDatabase) = Unit

						override fun onUpgrade(
							db: SupportSQLiteDatabase,
							oldVersion: Int,
							newVersion: Int,
						) = Unit
					},
				).build(),
		)

	private fun openHelperFactory(): SupportSQLiteOpenHelper.Factory = CoGoSQLite.openHelperFactory()

	private fun writeExportLocked(
		out: SupportSQLiteDatabase,
		sid: Long,
	): Int {
		out.execSQL("CREATE TABLE $EXPORT_META (name TEXT PRIMARY KEY, value TEXT NOT NULL)")
		for ((name, value) in exportMeta) {
			val values =
				ContentValues().apply {
					put("name", name)
					put("value", value)
				}
			out.insert(EXPORT_META, CONFLICT_ABORT, values)
		}
		val columns =
			exportColumns.joinToString(", ") { col ->
				when {
					col == "_key" -> "_key TEXT NOT NULL"
					col == "_payload" -> "_payload BLOB NOT NULL"
					col in codedColumns || col in internedColumns -> "$col INTEGER"
					else -> "$col TEXT"
				}
			}
		out.execSQL("CREATE TABLE $EXPORT_ROWS ($columns)")
		out.execSQL("CREATE TABLE $EXPORT_STRINGS (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
		out.execSQL("CREATE TABLE $EXPORT_PACKAGES (name TEXT NOT NULL, parent TEXT NOT NULL)")

		val rowInsert = out.compileStatement("INSERT INTO $EXPORT_ROWS VALUES (${placeholders(exportColumns.size)})")
		val usedIds = HashSet<Long>()
		var rows = 0
		val args = arrayOf<Any>(sid)
		db.query("SELECT ${exportColumns.joinToString(", ")} FROM $tableName WHERE _sid = ? ORDER BY _khash", args).use { c ->
			while (c.moveToNext()) {
				rowInsert.clearBindings()
				for (i in exportColumns.indices) {
					val col = exportColumns[i]
					when {
						c.isNull(i) -> {
							rowInsert.bindNull(i + 1)
						}

						col == "_payload" -> {
							rowInsert.bindBlob(i + 1, c.getBlob(i))
						}

						col in internedColumns -> {
							val id = c.getLong(i)
							usedIds.add(id)
							rowInsert.bindLong(i + 1, id)
						}

						col in codedColumns -> {
							rowInsert.bindLong(i + 1, c.getLong(i))
						}

						else -> {
							rowInsert.bindString(i + 1, c.getString(i))
						}
					}
				}
				rowInsert.executeInsert()
				rows++
			}
		}
		rowInsert.close()
		for (chunk in usedIds.sorted().chunked(DELETE_CHUNK_SIZE)) {
			val sql = "SELECT id, value FROM $stringsTableName WHERE id IN (${placeholders(chunk.size)})"
			db.query(sql, chunk.toTypedArray()).use { c ->
				while (c.moveToNext()) {
					val values =
						ContentValues().apply {
							put("id", c.getLong(0))
							put("value", c.getString(1))
						}
					out.insert(EXPORT_STRINGS, CONFLICT_ABORT, values)
				}
			}
		}
		db.query("SELECT name, parent FROM $packagesTableName WHERE _sid = ? ORDER BY name", args).use { c ->
			while (c.moveToNext()) {
				val values =
					ContentValues().apply {
						put("name", c.getString(0))
						put("parent", c.getString(1))
					}
				out.insert(EXPORT_PACKAGES, CONFLICT_ABORT, values)
			}
		}
		return rows
	}

	/**
	 * Replaces [sourceId]'s rows and packages with those in [file], written by [exportSource] of an index
	 * with the same table, [formatVersion] and columns, and records [fingerprint]. It runs as an
	 * [insertSource] pass: the source stays in view, each batch of [IndexWriteSettings.batchSize] rows is
	 * one transaction, and the last records the fingerprint and moves the paths waiting for the source.
	 * Each row's key hash is computed here, and each interned value gets this index's `id`.
	 *
	 * Throws [IllegalArgumentException] for a file whose `meta` does not match, and nothing is written
	 * then. A pass that fails or is cancelled part-way leaves no fingerprint, so the source is indexed
	 * again by the next pass, as with [insertSource]. Returns the number of rows imported.
	 *
	 * [onRows], if given, is called after each batch commits, outside the lock, with the rows imported so far.
	 */
	suspend fun importSource(
		sourceId: String,
		fingerprint: String,
		file: File,
		onRows: ((Int) -> Unit)? = null,
	): Int =
		withContext(Dispatchers.IO) {
			openFile(file).use { helper ->
				val src = helper.writableDatabase
				val meta =
					src.query("SELECT name, value FROM $EXPORT_META").use { c ->
						buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
					}
				require(meta == exportMeta) { "${file.name} does not match index $name: $meta" }
				val strings = HashMap<Long, String>()
				src.query("SELECT id, value FROM $EXPORT_STRINGS").use { c ->
					while (c.moveToNext()) strings[c.getLong(0)] = c.getString(1)
				}
				val packages =
					src.query("SELECT name, parent FROM $EXPORT_PACKAGES").use { c ->
						buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
					}
				val pass = ifOpen("importSource", null) { beginPassLocked(sourceId, fingerprint) } ?: return@withContext 0
				var rows = 0
				src.query("SELECT ${exportColumns.joinToString(", ")} FROM $EXPORT_ROWS").use { cursor ->
					var done = false
					while (!done) {
						ensureActive()
						done =
							ifOpen("importSource", true) {
								importBatchLocked(cursor, strings, packages, pass).let { (count, last) ->
									rows += count
									last
								}
							}
						onRows?.invoke(rows)
					}
				}
				rows
			}
		}

	/**
	 * Imports up to [IndexWriteSettings.batchSize] rows of [cursor] in one transaction under [pass]'s
	 * generation. Once the cursor is exhausted, the same transaction writes [packages] and completes the
	 * pass. Returns the rows written and whether the pass completed.
	 */
	private fun importBatchLocked(
		cursor: Cursor,
		strings: Map<Long, String>,
		packages: List<Pair<String, String>>,
		pass: SourcePass,
	): Pair<Int, Boolean> {
		var moved = emptyMap<String, Long>()
		var count = 0
		var last = false
		db.beginTransaction()
		pendingIds.clear()
		try {
			checkPassSourceLocked(pass)
			val stmt = insertStatement ?: db.compileStatement(insertSql).also { insertStatement = it }
			while (count < writeSettings.batchSize) {
				if (!cursor.moveToNext()) {
					last = true
					break
				}
				importRowLocked(stmt, cursor, strings, pass)
				count++
			}
			if (last) {
				for ((pkg, parent) in packages) {
					val cv =
						ContentValues().apply {
							put("_sid", pass.sid)
							put("name", pkg)
							put("parent", parent)
							put("_gen", pass.generation)
						}
					db.insert(packagesTableName, CONFLICT_REPLACE, cv)
				}
				moved = completePassLocked(pass)
			}
			db.setTransactionSuccessful()
		} finally {
			db.endTransaction()
		}
		if (committedIds.size + pendingIds.size > INTERNED_CACHE_LIMIT) committedIds.clear()
		committedIds.putAll(pendingIds)
		pendingIds.clear()
		sourceMap.addAll(moved)
		return count to last
	}

	/** Writes the [exportColumns] row at [cursor] through [stmt], the [insertSql] statement. */
	private fun importRowLocked(
		stmt: SupportSQLiteStatement,
		cursor: Cursor,
		strings: Map<Long, String>,
		pass: SourcePass,
	) {
		// Column 0 is the stored key; field j is column 1 + j.
		fun text(field: String): String? {
			val i = 1 + fieldPositions.getValue(field)
			if (cursor.isNull(i)) return null
			return when (field) {
				in internedFields -> strings[cursor.getLong(i)] ?: error("Interned id ${cursor.getLong(i)} has no value")
				in codedFields -> decodedFields.getValue(field).getValue(cursor.getLong(i))
				else -> cursor.getString(i)
			}
		}
		val stored = cursor.getString(0)
		val key = fullKey(stored, keyPrefixField?.let { mapOf(it to text(it)) }.orEmpty())
		stmt.bindString(1, stored)
		stmt.bindLong(2, keyHash(key))
		stmt.bindLong(3, pass.sid)
		var i = 4
		for ((j, field) in descriptor.fields.withIndex()) {
			val col = 1 + j
			when {
				cursor.isNull(col) -> stmt.bindNull(i)
				field.name in internedFields -> stmt.bindLong(i, internedIdLocked(checkNotNull(text(field.name))))
				field.name in codedFields -> stmt.bindLong(i, cursor.getLong(col))
				else -> stmt.bindString(i, cursor.getString(col))
			}
			i++
		}
		stmt.bindBlob(i++, cursor.getBlob(exportColumns.size - 1))
		stmt.bindLong(i, pass.generation)
		stmt.executeInsert()
	}

	/** The columns an [exportSource] file stores per row, in order: the stored key, each field, the payload. */
	private val exportColumns: List<String> by lazy {
		listOf("_key") + descriptor.fields.map { fieldColumns.getValue(it.name) } + "_payload"
	}

	/** Each field's position in [IndexDescriptor.fields]. */
	private val fieldPositions: Map<String, Int> by lazy { descriptor.fields.withIndex().associate { (i, f) -> f.name to i } }

	/** The columns of the coded fields. */
	private val codedColumns: Set<String> by lazy { codedFields.keys.mapTo(HashSet()) { fieldColumns.getValue(it) } }

	/** What an [exportSource] file's `meta` table holds; [importSource] requires the same. */
	private val exportMeta: Map<String, String> by lazy {
		mapOf("table" to tableName, "format" to formatVersion.toString(), "columns" to exportColumns.joinToString(","))
	}

	override suspend fun sourceFingerprint(sourceId: String): String? =
		withContext(Dispatchers.IO) {
			ifOpen("sourceFingerprint", null) {
				db
					.query(
						"SELECT _fingerprint FROM $sourcesTableName WHERE _source_id = ?",
						arrayOf(sourceId),
					).use { if (it.moveToFirst()) it.getString(0) else null }
			}
		}

	override suspend fun sourceFingerprints(): Map<String, String> =
		withContext(Dispatchers.IO) {
			ifOpen("sourceFingerprints", emptyMap()) {
				db.query("SELECT _source_id, _fingerprint FROM $sourcesTableName WHERE _fingerprint IS NOT NULL").use { cursor ->
					buildMap {
						while (cursor.moveToNext()) {
							put(cursor.getString(0), cursor.getString(1))
						}
					}
				}
			}
		}

	override fun subpackages(
		parent: String,
		sourceIds: Collection<String>?,
	): Set<String> =
		runBlocking {
			ifOpen("subpackages", emptySet()) {
				val names = HashSet<String>()
				for (chunk in sidChunks(resolveScope(null, sourceIds))) {
					val (sql, args) = buildSubpackagesQuery(parent, chunk)
					db.query(sql, args.toTypedArray()).use {
						while (it.moveToNext()) {
							names.add(it.getString(0))
						}
					}
				}
				names
			}
		}

	override fun containsPackage(
		name: String,
		sourceIds: Collection<String>?,
	): Boolean =
		runBlocking {
			ifOpen("containsPackage", false) {
				sidChunks(resolveScope(null, sourceIds)).any { chunk ->
					val (sql, args) = buildContainsPackageQuery(name, chunk)
					db.query(sql, args.toTypedArray()).use { it.moveToFirst() }
				}
			}
		}

	/**
	 * Inserts [entries] in transactions of [IndexWriteSettings.batchSize] rows, taking the lock per
	 * batch so reads can interleave with a long insert. A [pass] completes in the last transaction,
	 * which runs even when there are no entries, so an empty source is still recorded as indexed.
	 *
	 * With [IndexWriteSettings.readAhead], [entries] is collected in a coroutine of its own into a
	 * buffer of that many entries, so the scan keeps going while this one waits for the lock and
	 * writes. Cancelling this coroutine cancels the scan's too.
	 *
	 * Checks for cancellation before each transaction: [Mutex.withLock] only checks it while
	 * actually suspended waiting for the lock, and its uncontended fast path never suspends, so a
	 * caller cancelled mid-scan (see [org.appdevforall.codeonthego.indexing.util.BackgroundIndexer])
	 * would otherwise keep committing batches indefinitely.
	 */
	private suspend fun insertBatched(
		entries: Flow<T>,
		pass: SourcePass?,
	) = withContext(Dispatchers.IO) {
		val batchSize = writeSettings.batchSize
		val source = if (writeSettings.readAhead > 0) entries.buffer(writeSettings.readAhead) else entries
		val batch = mutableListOf<T>()
		source.collect { entry ->
			batch.add(entry)
			if (batch.size >= batchSize) {
				ensureActive()
				ifOpen("insert") { insertBatchLocked(batch, pass, completing = false) }
				batch.clear()
			}
		}
		if (batch.isNotEmpty() || pass != null) {
			ensureActive()
			ifOpen("insert") { insertBatchLocked(batch, pass, completing = pass != null) }
		}
	}

	override suspend fun insert(entry: T) =
		withContext(Dispatchers.IO) {
			ifOpen("insert") { insertBatchLocked(listOf(entry), pass = null, completing = false) }
		}

	override suspend fun removeBySource(sourceId: String) = removeBySources(listOf(sourceId))

	/**
	 * Remove every row of the sources in [sourceIds], with their sources rows and fingerprints,
	 * using a single SQLite transaction. The ids are split into chunks of at most
	 * [DELETE_CHUNK_SIZE] so each `DELETE ... IN (?, ?, ...)` stays within SQLite's
	 * bound-parameter limit; all chunks run inside the one transaction, so the batch commits
	 * atomically (an empty [sourceIds] is a no-op and opens no transaction).
	 *
	 * @param sourceIds Source ids whose rows should be deleted.
	 */
	override suspend fun removeBySources(sourceIds: Collection<String>) =
		withContext(Dispatchers.IO) {
			if (sourceIds.isEmpty()) return@withContext
			ifOpen("removeBySources") {
				db.beginTransaction()
				try {
					for (chunk in sourceIds.chunked(DELETE_CHUNK_SIZE)) {
						val placeholders = chunk.joinToString(",") { "?" }
						val sids = "SELECT _sid FROM $sourcesTableName WHERE _source_id IN ($placeholders)"
						val args = chunk.toTypedArray()
						if (contentIdentity) {
							db.execSQL("DELETE FROM $pathsTableName WHERE _sid IN ($sids)", args)
							db.execSQL("UPDATE $pathsTableName SET _next_sid = NULL, _next_stat = NULL WHERE _next_sid IN ($sids)", args)
						}
						db.execSQL("DELETE FROM $tableName WHERE _sid IN ($sids)", args)
						db.execSQL("DELETE FROM $packagesTableName WHERE _sid IN ($sids)", args)
						db.execSQL("DELETE FROM $sourcesTableName WHERE _source_id IN ($placeholders)", args)
					}
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				if (contentIdentity) reloadSourceMapLocked() else sourcesRemovedLocked(sourceIds)
			}
		}

	override suspend fun clear() =
		withContext(Dispatchers.IO) {
			ifOpen("clear") {
				db.beginTransaction()
				try {
					db.execSQL("DELETE FROM $tableName")
					db.execSQL("DELETE FROM $sourcesTableName")
					db.execSQL("DELETE FROM $packagesTableName")
					if (contentIdentity) db.execSQL("DELETE FROM $pathsTableName")
					if (internedFields.isNotEmpty()) db.execSQL("DELETE FROM $stringsTableName")
					committedIds.clear()
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				sourceMap.clear()
			}
		}

	override val isContentAddressed: Boolean
		get() = contentIdentity

	private fun requireContentIdentity() = check(contentIdentity) { "Index '$name' does not key sources by content" }

	override suspend fun pathRecords(): Map<String, PathRecord> =
		withContext(Dispatchers.IO) {
			requireContentIdentity()
			ifOpen("pathRecords", emptyMap()) {
				db
					.query(
						"SELECT p._path, p._stat, s._source_id, s._fingerprint IS NOT NULL, p._next_stat, n._source_id " +
							"FROM $pathsTableName p JOIN $sourcesTableName s ON s._sid = p._sid " +
							"LEFT JOIN $sourcesTableName n ON n._sid = p._next_sid",
					).use { c ->
						buildMap {
							while (c.moveToNext()) {
								val record = PathRecord(c.getString(1), c.getString(2), c.getInt(3) == 1, c.getString(4), c.getString(5))
								put(c.getString(0), record)
							}
						}
					}
			}
		}

	override suspend fun linkPaths(
		links: Collection<PathLink>,
		now: Long,
	): Set<String> =
		withContext(Dispatchers.IO) {
			requireContentIdentity()
			if (links.isEmpty()) return@withContext emptySet()
			ifOpen("linkPaths", emptySet()) {
				val notIndexed = HashSet<String>()
				val moved = HashMap<String, Long>()
				db.beginTransaction()
				try {
					for (link in links) {
						val (sid, indexed) = sourceForIdentityLocked(link.identity, now)
						if (!indexed) notIndexed += link.identity
						if (linkPathLocked(link, sid, indexed)) moved[link.path] = sid
					}
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				sourceMap.addAll(moved)
				notIndexed
			}
		}

	override suspend fun unlinkPaths(paths: Collection<String>) =
		withContext(Dispatchers.IO) {
			requireContentIdentity()
			if (paths.isEmpty()) return@withContext
			ifOpen("unlinkPaths") {
				db.beginTransaction()
				try {
					for (chunk in paths.chunked(DELETE_CHUNK_SIZE)) {
						db.execSQL("DELETE FROM $pathsTableName WHERE _path IN (${placeholders(chunk.size)})", chunk.toTypedArray())
					}
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				sourceMap.removeAll(paths)
			}
		}

	/** [identity]'s `_sid`, its row created if needed, and whether it is complete; marks it used at [now]. */
	private fun sourceForIdentityLocked(
		identity: String,
		now: Long,
	): Pair<Long, Boolean> {
		db.execSQL("INSERT OR IGNORE INTO $sourcesTableName (_source_id) VALUES (?)", arrayOf<Any>(identity))
		// MAX: a clock that steps back never makes a source look older.
		db.execSQL(
			"UPDATE $sourcesTableName SET _last_used = MAX(_last_used, ?) WHERE _source_id = ?",
			arrayOf<Any>(now, identity),
		)
		return db
			.query("SELECT _sid, _fingerprint IS NOT NULL FROM $sourcesTableName WHERE _source_id = ?", arrayOf<Any>(identity))
			.use {
				check(it.moveToFirst()) { "No sources row for $identity" }
				it.getLong(0) to (it.getInt(1) == 1)
			}
	}

	/**
	 * Points [link]'s path at [sid] and returns whether the `_sid` it shows changed. It moves at once if
	 * the path is new, already shows [sid], shows an incomplete source, or [sid] is complete ([indexed]);
	 * otherwise [sid] waits in `_next_sid` until [completePassLocked] completes it, so a path never trades
	 * a complete source for a partial one.
	 */
	private fun linkPathLocked(
		link: PathLink,
		sid: Long,
		indexed: Boolean,
	): Boolean {
		val current =
			db
				.query(
					"SELECT p._sid, p._stat, p._next_sid, s._fingerprint IS NOT NULL FROM $pathsTableName p " +
						"JOIN $sourcesTableName s ON s._sid = p._sid WHERE p._path = ?",
					arrayOf<Any>(link.path),
				).use {
					if (!it.moveToFirst()) return@use null
					LinkState(it.getLong(0), it.getString(1), if (it.isNull(2)) null else it.getLong(2), it.getInt(3) == 1)
				}
		if (current != null && current.sid == sid && current.stat == link.stat && current.nextSid == null) return false
		if (current == null || current.sid == sid || !current.complete || indexed) {
			db.execSQL(
				"INSERT OR REPLACE INTO $pathsTableName (_path, _sid, _stat, _next_sid, _next_stat) VALUES (?, ?, ?, NULL, NULL)",
				arrayOf<Any>(link.path, sid, link.stat),
			)
			return current?.sid != sid
		}
		db.execSQL(
			"UPDATE $pathsTableName SET _next_sid = ?, _next_stat = ? WHERE _path = ?",
			arrayOf<Any>(sid, link.stat, link.path),
		)
		return false
	}

	/** A path's row in the paths table, and whether the source it shows is complete. */
	private class LinkState(
		val sid: Long,
		val stat: String,
		val nextSid: Long?,
		val complete: Boolean,
	)

	/** Rows [dropDetachedChunk] deletes per table per transaction; tests lower it. */
	@VisibleForTesting
	internal var pruneChunkSize = PRUNE_CHUNK_SIZE

	override suspend fun detachPrunable(
		protectPaths: Set<String>,
		cutoff: Long,
	): List<Long> =
		withContext(Dispatchers.IO) {
			requireContentIdentity()
			ifOpen("detachPrunable", emptyList()) {
				val unlinked = ArrayList<String>()
				db.beginTransaction()
				try {
					for (sid in prunableSidsLocked(cutoff) - protectedSidsLocked(protectPaths)) {
						val args = arrayOf<Any>(sid)
						db.query("SELECT _path FROM $pathsTableName WHERE _sid = ?", args).use { c ->
							while (c.moveToNext()) unlinked += c.getString(0)
						}
						db.execSQL("DELETE FROM $pathsTableName WHERE _sid = ?", args)
						db.execSQL("UPDATE $pathsTableName SET _next_sid = NULL, _next_stat = NULL WHERE _next_sid = ?", args)
						db.execSQL(
							"UPDATE $sourcesTableName SET _source_id = '$PRUNED_PREFIX' || _sid, _fingerprint = NULL WHERE _sid = ?",
							args,
						)
					}
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				sourceMap.removeAll(unlinked)
				db.query("SELECT _sid FROM $sourcesTableName WHERE _source_id LIKE '$PRUNED_PREFIX%'").use { c ->
					buildList { while (c.moveToNext()) add(c.getLong(0)) }
				}
			}
		}

	override suspend fun dropDetachedChunk(sid: Long): Boolean =
		withContext(Dispatchers.IO) {
			requireContentIdentity()
			ifOpen("dropDetachedChunk", true) {
				db.beginTransaction()
				try {
					val done = dropChunkLocked(sid)
					db.setTransactionSuccessful()
					done
				} finally {
					db.endTransaction()
				}
			}
		}

	/** The `_sid`s [paths] show or wait for. */
	private fun protectedSidsLocked(paths: Set<String>): Set<Long> {
		val out = HashSet<Long>()
		for (chunk in paths.chunked(DELETE_CHUNK_SIZE)) {
			val sql = "SELECT _sid, _next_sid FROM $pathsTableName WHERE _path IN (${placeholders(chunk.size)})"
			db.query(sql, chunk.toTypedArray()).use { c ->
				while (c.moveToNext()) {
					out += c.getLong(0)
					if (!c.isNull(1)) out += c.getLong(1)
				}
			}
		}
		return out
	}

	/**
	 * Unpinned sources not yet detached that are complete and reached by no path, or last used before
	 * [cutoff]. Both rules delete only unpinned sources (`_pinned = 0`); a source a bundle pinned is kept.
	 */
	private fun prunableSidsLocked(cutoff: Long): List<Long> =
		db
			.query(
				"SELECT s._sid FROM $sourcesTableName s WHERE s._pinned = 0 AND s._source_id NOT LIKE '$PRUNED_PREFIX%' " +
					"AND (s._last_used < ? OR " +
					"(s._fingerprint IS NOT NULL AND NOT EXISTS (SELECT 1 FROM $pathsTableName p WHERE p._sid = s._sid) " +
					"AND NOT EXISTS (SELECT 1 FROM $pathsTableName p WHERE p._next_sid = s._sid)))",
				arrayOf<Any>(cutoff),
			).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

	/**
	 * The condition that deletes one chunk of a source's symbol rows. Only the subquery names the source:
	 * with `_sid = ?` on the delete too, SQLite without `ANALYZE` statistics (API 30 and below) picks the
	 * primary key for it and reads all the source's remaining rows for every chunk.
	 */
	private fun pruneSymbolsWhere() = "rowid IN (SELECT rowid FROM $tableName WHERE _sid = ? LIMIT $pruneChunkSize)"

	/** Returns the plan of the statement that deletes one chunk of a source's symbol rows. */
	@VisibleForTesting
	internal fun explainPruneSymbols(): String = explain(SqlQuery("DELETE FROM $tableName WHERE ${pruneSymbolsWhere()}", listOf(1L)))

	/** Deletes up to [pruneChunkSize] symbol rows of [sid], else package rows, else its sources row; true once gone. */
	private fun dropChunkLocked(sid: Long): Boolean {
		if (db.delete(tableName, pruneSymbolsWhere(), arrayOf<Any>(sid)) > 0) return false
		val args = arrayOf<Any>(sid, sid)
		val packages = "_sid = ? AND name IN (SELECT name FROM $packagesTableName WHERE _sid = ? LIMIT $pruneChunkSize)"
		if (db.delete(packagesTableName, packages, args) > 0) return false
		db.delete(sourcesTableName, "_sid = ? AND _source_id LIKE '$PRUNED_PREFIX%'", arrayOf<Any>(sid))
		return true
	}

	/**
	 * Sets [identity]'s `_pinned` to [bundle], the shipped bundle that holds it, so pruning keeps it; 0 unpins.
	 * ADFA-7441's build of the prebuilt index pins the libraries it imports.
	 */
	suspend fun setPinned(
		identity: String,
		bundle: Int,
	) = withContext(Dispatchers.IO) {
		ifOpen("setPinned") {
			db.execSQL("UPDATE $sourcesTableName SET _pinned = ? WHERE _source_id = ?", arrayOf<Any>(bundle, identity))
		}
	}

	/**
	 * Brings the pins another bundle set up to date with [bundle], the one CoGo now ships, whose identities are
	 * [shipped]: a source an earlier bundle pinned stays pinned, now to [bundle], if [bundle] still ships it, and is
	 * unpinned otherwise, so pruning can remove it once no project uses it. Returns how many sources it unpinned.
	 */
	suspend fun updatePins(
		bundle: Int,
		shipped: Set<String>,
	): Int =
		withContext(Dispatchers.IO) {
			ifOpen("updatePins", 0) {
				val stale =
					db
						.query(
							"SELECT _sid, _source_id FROM $sourcesTableName WHERE _pinned <> 0 AND _pinned <> ?",
							arrayOf<Any>(bundle),
						).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }
				if (stale.isEmpty()) return@ifOpen 0
				var unpinned = 0
				db.beginTransaction()
				try {
					for ((sid, identity) in stale) {
						val pin = if (identity in shipped) bundle else 0
						if (pin == 0) unpinned++
						db.execSQL("UPDATE $sourcesTableName SET _pinned = ? WHERE _sid = ?", arrayOf<Any>(pin, sid))
					}
					db.setTransactionSuccessful()
				} finally {
					db.endTransaction()
				}
				unpinned
			}
		}

	/**
	 * Creates the table's secondary indexes, which an index opened with
	 * [IndexWriteSettings.deferTableIndexes] does not: indexing rows all at once, after they are inserted,
	 * is faster than keeping every index current row by row. An index opened without that setting creates
	 * any that are missing, so a database whose build stopped before this still gets them.
	 */
	suspend fun createTableIndexes() =
		withContext(Dispatchers.IO) {
			ifOpen("createTableIndexes") { createTableIndexes(db) }
		}

	/**
	 * Collects the statistics SQLite's query planner uses to choose between this table's indexes.
	 *
	 * This runs `ANALYZE` rather than `PRAGMA optimize`, which decides per table whether to analyze
	 * and, in older SQLite versions, only considers tables queried on the same connection: reads run
	 * on the pool's other connections, so right after indexing it could analyze nothing. The
	 * analysis limit samples each index instead of reading all of it. Both statements share one
	 * transaction so they run on the same connection.
	 *
	 * On SQLite older than 3.32 (API 30 and below) this does not analyze. Those versions ignore the
	 * unknown analysis limit and read every index in full, which on a large table holds the lock
	 * that queries wait on for too long. Queries there rely on their selective predicates alone.
	 *
	 * Then, on every version, it checkpoints the write-ahead log and truncates it to zero bytes, last,
	 * so the statistics `ANALYZE` writes are folded in too. A pass ends with up to
	 * [IndexWriteSettings.walAutocheckpointPages] pages still in the log, which with
	 * [IndexWriteSettings.BULK] is about 40 MB that would otherwise stay on disk until the next
	 * checkpoint. A reader of the same file in another connection's transaction makes it wait for the
	 * connection's busy timeout and then stop without truncating the log, though it may have copied
	 * some of it into the database; the next call tries again.
	 */
	override suspend fun optimize() =
		withContext(Dispatchers.IO) {
			ifOpen("optimize") {
				analyzeLocked()
				// Stepped: a checkpoint runs when the statement does, not when it is prepared.
				db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
			}
		}

	private fun analyzeLocked() {
		val version = db.query("SELECT sqlite_version()").use { if (it.moveToFirst()) it.getString(0) else "" }
		if (!supportsAnalysisLimit(version)) {
			log.debug("Not analyzing {}: SQLite {} has no analysis limit", tableName, version)
			return
		}
		db.beginTransaction()
		try {
			db.query("PRAGMA analysis_limit = $ANALYSIS_LIMIT").close()
			db.execSQL("ANALYZE $tableName")
			db.setTransactionSuccessful()
		} finally {
			db.endTransaction()
		}
	}

	override fun close() {
		if (Looper.getMainLooper() == Looper.myLooper()) {
			log.warn(
				"SQLiteIndex.close() called on the main thread; waiting on mutex and closing db may block and cause ANR",
			)
		}
		runBlocking {
			mutex.withLock {
				if (closed) return@withLock
				closed = true
				insertStatement?.close()
				insertStatement = null
				internedSelect?.close()
				internedSelect = null
				internedInsert?.close()
				internedInsert = null
				db.close()
			}
		}
	}

	private suspend inline fun <R> ifOpen(
		operation: String,
		default: R,
		crossinline block: () -> R,
	): R =
		mutex.withLock {
			if (closed) {
				reportUseAfterClose(operation)
				default
			} else {
				block()
			}
		}

	private suspend inline fun ifOpen(
		operation: String,
		crossinline block: () -> Unit,
	) = ifOpen(operation, Unit, block)

	/*
	 * A closed index answers with empty results, which callers cannot tell from a genuinely empty
	 * index, so the first such call is logged with its stack to name whoever still holds it. Once the
	 * owning session has ended its remaining work is expected to hit closed indexes, so that is DEBUG.
	 * Called under [mutex].
	 */
	private fun reportUseAfterClose(operation: String) {
		if (useAfterCloseReported) return
		useAfterCloseReported = true
		if (lifetime?.isEnded == true) {
			log.debug("Index '{}' used after its session ended, in {}; returning an empty result", name, operation)
			return
		}
		log.error(
			"Index '{}' used after close in {}; returning an empty result",
			name,
			operation,
			IllegalStateException("Use of closed index '$name'"),
		)
	}

	/**
	 * The value of `PRAGMA [name]` on the connection that writes. Read inside a transaction, because
	 * Android runs a transaction on that connection and may run a plain read on another.
	 */
	@VisibleForTesting
	internal suspend fun writerPragma(name: String): String? =
		withContext(Dispatchers.IO) {
			ifOpen("writerPragma", null) { readWriterPragma(name) }
		}

	private fun readWriterPragma(name: String): String? {
		db.beginTransactionNonExclusive()
		try {
			return db.query("PRAGMA $name").use { if (it.moveToFirst()) it.getString(0) else null }
		} finally {
			db.endTransaction()
		}
	}

	/**
	 * Logs when [configureConnection]'s `secure_delete = OFF` hasn't reached the writing connection.
	 * The read's transaction takes the write lock for a moment, so a writer on another connection to
	 * the same file can make it fail; that is logged too, and doesn't fail the open.
	 */
	private fun checkSecureDeleteOff() {
		val secureDelete =
			try {
				readWriterPragma("secure_delete")
			} catch (e: SQLiteException) {
				log.warn("Index '{}' couldn't read PRAGMA secure_delete", name, e)
				return
			}
		if (secureDelete != "0") {
			log.warn("Index '{}' has PRAGMA secure_delete {}, not 0: deletes overwrite the pages they free", name, secureDelete)
		}
	}

	suspend fun size(): Int =
		withContext(Dispatchers.IO) {
			ifOpen("size", 0) {
				val cursor = db.query("SELECT COUNT(*) FROM $tableName")
				cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
			}
		}

	/**
	 * Turns secure delete off and applies [writeSettings]' connection settings while the helper opens
	 * the database, before any table is read or written.
	 *
	 * Through query(), not execSQL(): Android's execSQL rejects a PRAGMA that returns a row, as
	 * `wal_autocheckpoint` does. SQLite applies these settings while it prepares the statement, and
	 * Android prepares a PRAGMA on the primary connection, the one that writes. Android may then run
	 * the statement on a reader, which prepares it again and so takes the settings too; that's
	 * harmless. [checkSecureDeleteOff] reads the result back on the writing connection.
	 */
	@VisibleForTesting
	internal fun configureConnection(connection: SupportSQLiteDatabase) {
		connection.query("PRAGMA secure_delete = OFF").use { it.moveToFirst() }
		writeSettings.walAutocheckpointPages?.let { pages ->
			connection.query("PRAGMA wal_autocheckpoint = $pages").use { it.moveToFirst() }
		}
		writeSettings.cacheSizeKiB?.let { kib ->
			// A negative cache_size is in KiB rather than pages.
			connection.query("PRAGMA cache_size = -$kib").use { it.moveToFirst() }
		}
		if (!writeSettings.durable) {
			// After Android has set its own journal mode on the new connection, so this one stands.
			connection.query("PRAGMA journal_mode = MEMORY").use { it.moveToFirst() }
			connection.query("PRAGMA synchronous = OFF").use { it.moveToFirst() }
		}
	}

	/**
	 * Discards every table in [db] and recreates this index's own.
	 *
	 * The index is a cache of what the scanners produce, so a format change is handled by
	 * rebuilding rather than migrating: rows written by an older scanner are wrong, not just
	 * differently shaped.
	 */
	private fun rebuild(db: SupportSQLiteDatabase) {
		val tables =
			db.query(USER_TABLES_QUERY).use {
				buildList { while (it.moveToNext()) add(it.getString(0)) }
			}
		for (table in tables) {
			db.execSQL("DROP TABLE IF EXISTS \"$table\"")
		}
		createTable(db)
	}

	private fun createTable(db: SupportSQLiteDatabase) {
		val columns =
			buildString {
				append("_key TEXT NOT NULL, ")
				append("_khash INTEGER NOT NULL, ")
				append("_sid INTEGER NOT NULL, ")

				for (field in descriptor.fields) {
					val col = fieldColumns[field.name]!!
					append(if (field.name in codedFields || field.name in internedFields) "$col INTEGER, " else "$col TEXT, ")
				}

				append("_payload BLOB NOT NULL, ")
				append("_gen INTEGER NOT NULL DEFAULT 0, ")
				append("PRIMARY KEY (_sid, _khash)")
			}

		db.execSQL("CREATE TABLE IF NOT EXISTS $tableName ($columns)")
		// AUTOINCREMENT never reuses a removed source's number, so a stale scope cannot match another source.
		db.execSQL(
			"CREATE TABLE IF NOT EXISTS $sourcesTableName " +
				"(_sid INTEGER PRIMARY KEY AUTOINCREMENT, _source_id TEXT NOT NULL UNIQUE, _fingerprint TEXT, " +
				"_last_used INTEGER NOT NULL DEFAULT 0, _pinned INTEGER NOT NULL DEFAULT 0)",
		)
		if (contentIdentity) {
			db.execSQL(
				"CREATE TABLE IF NOT EXISTS $pathsTableName (_path TEXT NOT NULL PRIMARY KEY, _sid INTEGER NOT NULL, " +
					"_stat TEXT NOT NULL, _next_sid INTEGER, _next_stat TEXT) WITHOUT ROWID",
			)
			db.execSQL("CREATE INDEX IF NOT EXISTS idx_${pathsTableName}_sid ON $pathsTableName(_sid)")
			db.execSQL(
				"CREATE INDEX IF NOT EXISTS idx_${pathsTableName}_next_sid ON $pathsTableName(_next_sid) " +
					"WHERE _next_sid IS NOT NULL",
			)
		}

		db.execSQL(
			"CREATE TABLE IF NOT EXISTS $packagesTableName " +
				"(_sid INTEGER NOT NULL, name TEXT NOT NULL, parent TEXT NOT NULL, _gen INTEGER NOT NULL DEFAULT 0, " +
				"PRIMARY KEY (_sid, name)) WITHOUT ROWID",
		)
		db.execSQL(
			"CREATE INDEX IF NOT EXISTS idx_${packagesTableName}_parent ON $packagesTableName(parent, _sid)",
		)

		if (internedFields.isNotEmpty()) {
			db.execSQL(
				"CREATE TABLE IF NOT EXISTS $stringsTableName (id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE)",
			)
		}

		if (!writeSettings.deferTableIndexes) createTableIndexes(db)
	}

	/**
	 * Creates the table's secondary indexes: the key index, each field's and each composite one. The side
	 * tables' indexes are created with the tables.
	 */
	private fun createTableIndexes(db: SupportSQLiteDatabase) {
		if (descriptor.keyLookups) {
			db.execSQL("CREATE INDEX IF NOT EXISTS idx_${tableName}_key ON $tableName(_khash, _sid)")
		}

		for (field in descriptor.fields) {
			if (!hasFieldIndex(field) || field.name in compositeLeaders) continue
			val col = indexColumn(field.name)
			val where = if (field.sparse) " WHERE $col IS NOT NULL" else ""
			db.execSQL("CREATE INDEX IF NOT EXISTS ${fieldIndexName(field.name)} ON $tableName($col)$where")
		}

		for (index in descriptor.compositeIndexes) {
			val cols = index.fields.map(::indexColumn)
			// The indexed form, so a prefix query on a case-insensitive leader can prove the predicate.
			val where = index.partialOn?.let { " WHERE ${indexColumn(it)} IS NOT NULL" } ?: ""
			db.execSQL(
				"CREATE INDEX IF NOT EXISTS ${compositeIndexName(index)} ON $tableName(${cols.joinToString(", ")})$where",
			)
		}
	}

	/** What a field's SQL index holds: the NOCASE form for a prefix-searchable field. */
	private fun indexColumn(field: String): String = prefixColumns[field] ?: fieldColumns.getValue(field)

	/** Prefix-searchable: the NOCASE index serves exact matches too. Non-selective: never chosen. */
	private fun hasFieldIndex(field: IndexField): Boolean = field.prefixSearchable || field.selective

	private fun fieldIndexName(field: String): String = "idx_${tableName}_${indexNamePart(field)}"

	/** A field's part of an SQL index name: its column, or `f_{field}_lower` for a NOCASE one (the name predates it). */
	private fun indexNamePart(field: String): String {
		val column = fieldColumns.getValue(field)
		return if (field in prefixColumns) "${column}_lower" else column
	}

	/** SQLite compares index names with ASCII case folding, so names that differ only that way are the same. */
	private fun sqlNameKey(name: String): String = asciiLowercase(name)

	private fun compositeIndexName(index: CompositeIndex): String {
		val parts = index.fields.joinToString("_") { indexNamePart(it) }
		return "idx_${tableName}_$parts"
	}

	/** Starts a pass: gets or creates the sources row, clears its fingerprint, picks the next generation. */
	private fun beginPassLocked(
		sourceId: String,
		fingerprint: String,
	): SourcePass {
		val created = HashMap<String, Long>()
		db.beginTransaction()
		val pass =
			try {
				val sid = sidLocked(sourceId, created)
				db.execSQL("UPDATE $sourcesTableName SET _fingerprint = NULL WHERE _sid = ?", arrayOf<Any>(sid))
				val generation =
					db
						.query(
							"SELECT MAX(IFNULL((SELECT MAX(_gen) FROM $tableName WHERE _sid = ?1), 0), " +
								"IFNULL((SELECT MAX(_gen) FROM $packagesTableName WHERE _sid = ?1), 0)) + 1",
							arrayOf<Any>(sid),
						).use { if (it.moveToFirst()) it.getLong(0) else 1L }
				db.setTransactionSuccessful()
				SourcePass(sourceId, sid, fingerprint, generation)
			} finally {
				db.endTransaction()
			}
		sourcesAddedLocked(created)
		return pass
	}

	/**
	 * Returns [sourceId]'s `_sid`, creating its sources row (no fingerprint) if it has none; a new row
	 * goes into [created], which the caller adds to [sourceMap] once its transaction commits. Never
	 * `INSERT OR REPLACE`: that deletes the row, and AUTOINCREMENT then gives the source a new `_sid`.
	 */
	private fun sidLocked(
		sourceId: String,
		created: MutableMap<String, Long>,
	): Long {
		// In content-identity mode the map holds paths, never source ids.
		if (!contentIdentity) sourceMap.sidOf(sourceId)?.let { return it }
		created[sourceId]?.let { return it }
		db.execSQL("INSERT OR IGNORE INTO $sourcesTableName (_source_id) VALUES (?)", arrayOf<Any>(sourceId))
		val sid =
			db.query("SELECT _sid FROM $sourcesTableName WHERE _source_id = ?", arrayOf<Any>(sourceId)).use {
				check(it.moveToFirst()) { "No sources row for $sourceId" }
				it.getLong(0)
			}
		created[sourceId] = sid
		return sid
	}

	private fun entrySidLocked(
		entry: T,
		pass: SourcePass?,
		created: MutableMap<String, Long>,
	): Long = if (pass != null && entry.sourceId == pass.sourceId) pass.sid else sidLocked(entry.sourceId, created)

	/**
	 * Writes [entries] under [pass]'s generation, if any. The last batch of a pass ([completing]) also
	 * deletes the source's older generations, records its fingerprint and, in content-identity mode, moves
	 * the paths waiting for it, all in the same transaction.
	 */
	private fun insertBatchLocked(
		entries: List<T>,
		pass: SourcePass?,
		completing: Boolean,
	) {
		val generation = pass?.generation ?: 0L
		val created = HashMap<String, Long>()
		var moved = emptyMap<String, Long>()
		db.beginTransaction()
		pendingIds.clear()
		try {
			if (pass != null) checkPassSourceLocked(pass)
			for (entry in entries) {
				insertRowLocked(entry, entrySidLocked(entry, pass, created), generation)
			}
			insertPackagesLocked(entries, pass, created, generation)
			if (completing) moved = completePassLocked(checkNotNull(pass))
			db.setTransactionSuccessful()
		} finally {
			db.endTransaction()
		}
		// Reached only once the transaction committed: a rolled-back one leaves no `id` behind.
		if (committedIds.size + pendingIds.size > INTERNED_CACHE_LIMIT) committedIds.clear()
		committedIds.putAll(pendingIds)
		pendingIds.clear()
		sourcesAddedLocked(created)
		sourceMap.addAll(moved)
	}

	/**
	 * Writes one row through [insertStatement], binding every column, so a field the entry has no
	 * value for is written as NULL.
	 */
	private fun insertRowLocked(
		entry: T,
		sid: Long,
		generation: Long,
	) {
		val stmt = insertStatement ?: db.compileStatement(insertSql).also { insertStatement = it }
		val values = descriptor.fieldValues(entry)
		stmt.bindString(1, storedKey(entry.key, values))
		stmt.bindLong(2, keyHash(entry.key))
		stmt.bindLong(3, sid)
		var i = 4
		for (field in descriptor.fields) {
			val value = values[field.name]
			when {
				value == null -> stmt.bindNull(i)
				field.name in codedFields -> stmt.bindLong(i, codeOf(field.name, value).toLong())
				field.name in internedFields -> stmt.bindLong(i, internedIdLocked(value))
				else -> stmt.bindString(i, value)
			}
			i++
		}
		stmt.bindBlob(i++, descriptor.serialize(entry))
		stmt.bindLong(i, generation)
		stmt.executeInsert()
	}

	/** Fails [pass] if its source was removed since it began: it would write a new `_sid` but complete the old. */
	private fun checkPassSourceLocked(pass: SourcePass) {
		val current =
			db.query("SELECT _source_id FROM $sourcesTableName WHERE _sid = ?", arrayOf<Any>(pass.sid)).use {
				if (it.moveToFirst()) it.getString(0) else null
			}
		check(current == pass.sourceId) { "Source ${pass.sourceId} was removed during its pass" }
	}

	/**
	 * Drops [pass]'s older generations and records its fingerprint. In content-identity mode it also moves
	 * every path waiting for the source onto it (the flip), and returns those paths for [sourceMap], which
	 * the caller changes once the transaction commits.
	 */
	private fun completePassLocked(pass: SourcePass): Map<String, Long> {
		val args = arrayOf<Any>(pass.sid, pass.generation)
		db.execSQL("DELETE FROM $tableName WHERE _sid = ? AND _gen <> ?", args)
		db.execSQL("DELETE FROM $packagesTableName WHERE _sid = ? AND _gen <> ?", args)
		db.execSQL("UPDATE $sourcesTableName SET _fingerprint = ? WHERE _sid = ?", arrayOf<Any>(pass.fingerprint, pass.sid))
		if (!contentIdentity) return emptyMap()
		val waiting =
			db.query("SELECT _path FROM $pathsTableName WHERE _next_sid = ?", arrayOf<Any>(pass.sid)).use { c ->
				buildMap { while (c.moveToNext()) put(c.getString(0), pass.sid) }
			}
		db.execSQL(
			"UPDATE $pathsTableName SET _sid = _next_sid, _stat = _next_stat, _next_sid = NULL, _next_stat = NULL " +
				"WHERE _next_sid = ?",
			arrayOf<Any>(pass.sid),
		)
		return waiting
	}

	/**
	 * Records the packages of [entries] and their ancestors under [generation]. Must run inside the
	 * entries' transaction. A package already recorded for the source takes the new generation.
	 */
	private fun insertPackagesLocked(
		entries: List<T>,
		pass: SourcePass?,
		created: MutableMap<String, Long>,
		generation: Long,
	) {
		val seen = HashSet<Pair<Long, String>>()
		for (entry in entries) {
			val name = descriptor.packageOf(entry) ?: continue
			val sid = entrySidLocked(entry, pass, created)
			for (pkg in packageWithAncestors(name)) {
				if (!seen.add(sid to pkg)) {
					break
				}
				val cv =
					ContentValues().apply {
						put("_sid", sid)
						put("name", pkg)
						put("parent", parentPackage(pkg))
						put("_gen", generation)
					}
				db.insert(packagesTableName, CONFLICT_REPLACE, cv)
			}
		}
	}

	/**
	 * Rebuilds [sourceMap] from the paths table in content-identity mode, else from the sources table; on
	 * open, before another thread can reach it, and after removeBySources in content-identity mode.
	 */
	private fun reloadSourceMapLocked() {
		val sids = HashMap<String, Long>()
		val sql = if (contentIdentity) "SELECT _path, _sid FROM $pathsTableName" else "SELECT _source_id, _sid FROM $sourcesTableName"
		db.query(sql).use {
			while (it.moveToNext()) sids[it.getString(0)] = it.getLong(1)
		}
		sourceMap.clear()
		sourceMap.addAll(sids)
	}

	/** Adds what a committed transaction [created]; not a reload, as the Kotlin file index adds a source per insert. */
	private fun sourcesAddedLocked(created: Map<String, Long>) {
		if (!contentIdentity) sourceMap.addAll(created)
	}

	private fun sourcesRemovedLocked(sourceIds: Collection<String>) {
		sourceMap.removeAll(sourceIds)
	}

	/** One [insertSource] pass: the source, its `_sid`, the fingerprint it records, the generation it writes. */
	private data class SourcePass(
		val sourceId: String,
		val sid: Long,
		val fingerprint: String,
		val generation: Long,
	)

	private data class SqlQuery(
		val sql: String,
		val args: List<Any>,
	)

	private class StoredRow(
		val sourceId: String,
		val key: String,
		val restored: Map<String, String?>,
		val payload: ByteArray,
	)

	/**
	 * Reads a [rowColumns] row once per path in [scope] for its `_sid`, so a source several paths reach
	 * is reported under each. A null scope occurs only in path mode, where each `_sid` has one path, so
	 * a single row under its first path; in content-identity mode an unscoped read is scoped to every
	 * linked path. Empty if no path reaches the `_sid`. The copies share the decoded fields and payload.
	 */
	private fun readRows(
		cursor: Cursor,
		scope: Map<Long, List<String>>?,
	): List<StoredRow> {
		val sid = cursor.getLong(0)
		val paths = if (scope == null) listOfNotNull(sourceMap.firstPathOf(sid)) else scope[sid].orEmpty()
		if (paths.isEmpty()) return emptyList()
		val restored = HashMap<String, String?>(restoredFields.size)
		restoredFields.forEachIndexed { i, field ->
			val decoded = decodedFields[field]
			restored[field] =
				when {
					cursor.isNull(2 + i) -> null
					decoded != null -> decoded.getValue(cursor.getLong(2 + i))
					else -> cursor.getString(2 + i)
				}
		}
		val key = fullKey(cursor.getString(1), restored)
		val payload = cursor.getBlob(2 + restoredFields.size)
		return paths.map { StoredRow(it, key, restored, payload) }
	}

	/**
	 * The key as a row stores it: without [keyPrefixField]'s value when the key starts with it, whole
	 * otherwise. [WHOLE_KEY] marks a whole key behind a prefix it does not start with, and any stored
	 * form that would itself start with [WHOLE_KEY], so [fullKey] never misreads one.
	 */
	private fun storedKey(
		key: String,
		values: Map<String, String?>,
	): String {
		val prefix = keyPrefixField?.let { values[it] }
		val bare =
			when {
				prefix == null -> key
				key.startsWith(prefix) -> key.substring(prefix.length)
				else -> null
			}
		return if (bare == null || bare.startsWith(WHOLE_KEY)) WHOLE_KEY + key else bare
	}

	/** The key [storedKey] stored as [stored], given the row's restored fields. */
	private fun fullKey(
		stored: String,
		restored: Map<String, String?>,
	): String {
		if (stored.startsWith(WHOLE_KEY)) return stored.substring(1)
		val prefix = keyPrefixField?.let { restored[it] } ?: return stored
		return prefix + stored
	}

	private fun decode(row: StoredRow): T = descriptor.deserialize(row.payload, row.key, row.sourceId, row.restored)

	private fun effectiveLimit(query: IndexQuery) = if (query.limit > 0) query.limit else Int.MAX_VALUE

	/** The columns of the interned fields. */
	private val internedColumns: Set<String> by lazy { internedFields.mapTo(HashSet()) { fieldColumns.getValue(it) } }

	/** What a query selects for [field]'s value: the column, or for an interned field the value its `id` stands for. */
	private fun valueColumn(field: String): String {
		val col = fieldColumns.getValue(field)
		return if (field in internedFields) "(SELECT value FROM $stringsTableName WHERE id = $tableName.$col)" else col
	}

	/** The `id` of [value] in [stringsTableName], interning it if it is new; inside a write transaction only. */
	private fun internedIdLocked(value: String): Long {
		committedIds[value]?.let { return it }
		return pendingIds.getOrPut(value) {
			val select =
				internedSelect ?: db.compileStatement("SELECT id FROM $stringsTableName WHERE value = ?").also { internedSelect = it }
			select.bindString(1, value)
			try {
				select.simpleQueryForLong()
			} catch (_: SQLiteDoneException) {
				val insert =
					internedInsert ?: db.compileStatement("INSERT INTO $stringsTableName (value) VALUES (?)").also { internedInsert = it }
				insert.bindString(1, value)
				insert.executeInsert()
			}
		}
	}

	/** The code [value] of coded field [fieldName] is stored as. */
	private fun codeOf(
		fieldName: String,
		value: String,
	): Int = codedFields.getValue(fieldName)[value] ?: throw IllegalArgumentException("Field $fieldName has no code for $value")

	private fun placeholders(count: Int) = List(count) { "?" }.joinToString(",")

	/**
	 * The smallest string greater than every string starting with [prefix], or `null` when no such
	 * bound exists because [prefix] consists only of the highest representable character, U+FFFF.
	 *
	 * Increments the trailing character by code point, not by UTF-16 code unit: a supplementary
	 * character (one stored as a surrogate pair) is incremented as the single code point it
	 * represents. Incrementing only the low surrogate, in isolation, would produce a code unit pair
	 * SQLite decodes as an unrelated, smaller code point, putting the bound below [prefix] itself and
	 * making the range it feeds ([SQLiteIndex.buildWhereClause]) match nothing. When an increment
	 * would land in the surrogate range (`0xD800`-`0xDFFF`, which by itself encodes no character), the
	 * result steps over it to the first ordinary character above it, `0xE000`.
	 */
	private fun exclusiveUpperBound(prefix: String): String? {
		var end = prefix.length
		while (end > 0) {
			val isSupplementary = end >= 2 && Character.isSurrogatePair(prefix[end - 2], prefix[end - 1])
			val start = if (isSupplementary) end - 2 else end - 1
			val codePoint =
				if (isSupplementary) {
					Character.toCodePoint(prefix[end - 2], prefix[end - 1])
				} else {
					prefix[end - 1].code
				}
			val maxAtThisPosition = if (isSupplementary) Character.MAX_CODE_POINT else Char.MAX_VALUE.code

			if (codePoint == maxAtThisPosition) {
				end = start
				continue
			}

			val incremented = codePoint + 1
			val next =
				if (incremented in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) {
					Character.MAX_SURROGATE.code + 1
				} else {
					incremented
				}
			return prefix.substring(0, start) + String(Character.toChars(next))
		}
		return null
	}

	/** Escapes the LIKE metacharacters in [literal] so it matches only itself. */
	private fun escapeLikeLiteral(literal: String) =
		literal
			.replace("\\", "\\\\")
			.replace("%", "\\%")
			.replace("_", "\\_")

	/**
	 * The `_sid`s a scope reaches, each with every path its rows are reported under; null if unscoped.
	 * [sourceId] with [sourceIds] reaches [sourceId] only if [sourceIds] holds it. Unknown paths drop out.
	 * In content-identity mode an unscoped read reaches every source a path shows and nothing else, so a
	 * source being indexed for no path yet, or being pruned, stays out of package lookups too.
	 */
	private fun resolveScope(
		sourceId: String?,
		sourceIds: Collection<String>?,
	): Map<Long, List<String>>? {
		val requested =
			when {
				sourceId == null -> sourceIds
				sourceIds == null || sourceId in sourceIds -> listOf(sourceId)
				else -> emptyList()
			}
		if (requested != null) return sourceMap.resolve(requested)
		return if (contentIdentity) sourceMap.allPaths() else null
	}

	/**
	 * `IN (...)`-sized, disjoint lists of `_sid`, in the order of their paths. A single `null` chunk
	 * means unscoped; no chunks means the scope reaches no source, so the caller runs no statement.
	 *
	 * @param otherParameters The statement's bound parameters besides the chunk's own. A chunk holds
	 *               at most what remains of [MAX_BOUND_PARAMETERS] after them, and at least one id: a
	 *               statement whose other parameters alone exceed the limit fails in SQLite either way.
	 */
	private fun sidChunks(
		scope: Map<Long, List<String>>?,
		otherParameters: Int = 0,
	): List<List<Long>?> {
		val size = minOf(sourceIdChunkSize, MAX_BOUND_PARAMETERS - otherParameters).coerceAtLeast(1)
		return scope
			?.entries
			?.sortedBy { it.value.first() }
			?.map { it.key }
			?.chunked(size) ?: listOf(null)
	}

	/**
	 * The `_sid` chunks of the statements [buildWhereClause] builds for [query] over [scope], sized
	 * to leave room for its filter parameters. Every statement with a `WHERE` from [buildWhereClause]
	 * takes its chunks from here, so [boundParameterCounts] checks the chunking those statements use.
	 */
	private fun queryChunks(
		query: IndexQuery,
		scope: Map<Long, List<String>>?,
	) = sidChunks(scope, buildWhereClause(query, null).second.size)

	/** The bound-parameter count of each statement [query] runs, in order. */
	@VisibleForTesting
	internal fun boundParameterCounts(query: IndexQuery): List<Int> =
		queryChunks(query, resolveScope(query.sourceId, query.sourceIds))
			.map { buildWhereClause(query, it).second.size }

	private fun buildSelectQuery(
		query: IndexQuery,
		sidChunk: List<Long>?,
		limit: Int,
	): SqlQuery {
		val (where, args) = buildWhereClause(query, sidChunk)
		val sql =
			buildString {
				append("SELECT $rowColumns FROM $tableName")
				if (where.isNotEmpty()) {
					append(" WHERE ")
					append(where)
				}
				if (limit != Int.MAX_VALUE) {
					append(" LIMIT $limit")
				}
			}

		return SqlQuery(sql, args)
	}

	private fun buildDistinctQuery(
		column: String,
		query: IndexQuery,
		sidChunk: List<Long>?,
		limit: Int,
	): SqlQuery {
		val (where, args) = buildWhereClause(query, sidChunk)
		val filter = filterOnlyMarker(query)
		val sql =
			buildString {
				append("SELECT DISTINCT $column FROM $tableName WHERE $filter$column IS NOT NULL")
				if (where.isNotEmpty()) {
					append(" AND ")
					append(where)
				}
				if (limit != Int.MAX_VALUE) {
					append(" LIMIT $limit")
				}
			}
		// Distinct ids first, then their values: one lookup per value, not one per row.
		if (column in internedColumns) return SqlQuery("SELECT value FROM $stringsTableName WHERE id IN ($sql)", args)
		return SqlQuery(sql, args)
	}

	private fun buildSubpackagesQuery(
		parent: String,
		sidChunk: List<Long>?,
	): SqlQuery {
		val (scope, scopeArgs) = sourceScopeClause(sidChunk)
		return SqlQuery("SELECT DISTINCT name FROM $packagesTableName WHERE parent = ?$scope", listOf(parent) + scopeArgs)
	}

	/**
	 * Matches the parent as well as the name: the name alone has no index, while the parent is
	 * implied by the name and leads the `(parent, _sid)` index.
	 */
	private fun buildContainsPackageQuery(
		name: String,
		sidChunk: List<Long>?,
	): SqlQuery {
		val (scope, scopeArgs) = sourceScopeClause(sidChunk)
		return SqlQuery(
			"SELECT 1 FROM $packagesTableName WHERE parent = ? AND name = ?$scope LIMIT 1",
			listOf(parentPackage(name), name) + scopeArgs,
		)
	}

	/** An ` AND _sid IN (...)` clause for [sidChunk], or nothing when it is unscoped. */
	private fun sourceScopeClause(sidChunk: List<Long>?): Pair<String, List<Any>> {
		if (sidChunk == null) {
			return "" to emptyList()
		}
		val placeholders = sidChunk.joinToString(",") { "?" }
		return " AND _sid IN ($placeholders)" to sidChunk
	}

	/** Returns the plan of the first statement [subpackages] runs for [parent] and [sourceIds]. */
	@VisibleForTesting
	internal fun explainSubpackages(
		parent: String,
		sourceIds: Collection<String>?,
	): String = explain(buildSubpackagesQuery(parent, firstSidChunk(null, sourceIds)))

	/** Returns the plan of the first statement [containsPackage] runs for [name] and [sourceIds]. */
	@VisibleForTesting
	internal fun explainContainsPackage(
		name: String,
		sourceIds: Collection<String>?,
	): String = explain(buildContainsPackageQuery(name, firstSidChunk(null, sourceIds)))

	/** Returns the plan of the first statement [query] runs, one plan row per line. */
	@VisibleForTesting
	fun explainQuery(query: IndexQuery): String {
		val limit = if (query.key != null) Int.MAX_VALUE else effectiveLimit(query)
		return explain(buildSelectQuery(query, firstSidChunk(query), limit))
	}

	/** Returns the plan of the first statement [distinctValues] runs for [fieldName] and [query]. */
	@VisibleForTesting
	internal fun explainDistinctValues(
		fieldName: String,
		query: IndexQuery,
	): String {
		val col = fieldColumns[fieldName] ?: throw IllegalArgumentException("Unknown field: $fieldName")
		return explain(buildDistinctQuery(col, query, firstSidChunk(query), effectiveLimit(query)))
	}

	/** The first `_sid` chunk [query] runs; its scope must reach an indexed source. */
	private fun firstSidChunk(query: IndexQuery): List<Long>? {
		val scope = resolveScope(query.sourceId, query.sourceIds)
		return firstChunk(queryChunks(query, scope))
	}

	/** The first `_sid` chunk a package-tree statement over this scope runs; see [firstChunk]. */
	private fun firstSidChunk(
		sourceId: String?,
		sourceIds: Collection<String>?,
	): List<Long>? = firstChunk(sidChunks(resolveScope(sourceId, sourceIds)))

	/** The first of [chunks]; the scope they came from must reach an indexed source. */
	private fun firstChunk(chunks: List<List<Long>?>): List<Long>? {
		require(chunks.isNotEmpty()) { "A query scoped to no indexed sources runs no statement" }
		return chunks.first()
	}

	private fun explain(query: SqlQuery): String =
		runBlocking {
			ifOpen("explain", "") {
				db.query("EXPLAIN QUERY PLAN ${query.sql}", query.args.toTypedArray()).use { cursor ->
					val detail = cursor.getColumnIndexOrThrow("detail")
					buildList { while (cursor.moveToNext()) add(cursor.getString(detail)) }.joinToString("\n")
				}
			}
		}

	/**
	 * Whether [query] has a predicate its own SQL index narrows to few rows: a key (when the
	 * descriptor keeps [key lookups][IndexDescriptor.keyLookups]), a non-empty prefix, or a value
	 * match on a selective field. Without the key index a key is served by the primary key
	 * `(_sid, _khash)`, which needs the scope to stay eligible.
	 */
	private fun hasSelectivePredicate(query: IndexQuery): Boolean =
		(query.key != null && descriptor.keyLookups) ||
			query.exactMatch.keys.any { it in selectiveFields } ||
			query.anyOf.any { (field, values) -> field in selectiveFields && values.isNotEmpty() } ||
			query.prefixMatch.any { (field, prefix) -> field in fieldColumns && prefix.isNotEmpty() }

	/**
	 * The unary `+` that keeps a term out of SQL index selection when [query] has a selective
	 * predicate, and nothing otherwise. The term is still evaluated against every candidate row.
	 *
	 * Without statistics SQLite rates an `IN` list or an equality on any indexed column as good as a
	 * range, so a scope over hundreds of sources, or a kind, would otherwise choose the index and
	 * leave the selective predicate to be checked row by row. A query with no selective predicate
	 * keeps every term eligible, so its scope can still be served by the primary key.
	 *
	 * The trade-off: any non-empty prefix wins over the scope, even a one-character prefix under a
	 * single-source scope, where the scope would be narrower. Production scopes span hundreds of
	 * sources, so the prefix is the right choice for the queries that matter.
	 */
	private fun filterOnlyMarker(query: IndexQuery) = if (hasSelectivePredicate(query)) "+" else ""

	/**
	 * Builds the shared `WHERE` body for [query], restricted to [sidChunk] when it is source-scoped
	 * ([IndexQuery.sourceId] is part of that scope). Returns the clause without the `WHERE` keyword so
	 * both the row select and the distinct projection can splice it in.
	 */
	private fun buildWhereClause(
		query: IndexQuery,
		sidChunk: List<Long>?,
	): Pair<String, List<Any>> {
		query.requireDeclaredFields(descriptor)
		val where = StringBuilder()
		val args = mutableListOf<Any>()

		fun and(
			clause: String,
			vararg values: Any,
		) {
			if (where.isNotEmpty()) where.append(" AND ")
			where.append(clause)
			args.addAll(values)
		}

		val filter = filterOnlyMarker(query)

		fun filterUnlessSelective(field: String) = if (field in selectiveFields) "" else filter

		// The hash narrows to the key; query checks the rebuilt key, as two keys may share a hash.
		query.key?.let { and("_khash = ?", keyHash(it)) }

		if (sidChunk != null) {
			val placeholders = sidChunk.joinToString(",") { "?" }
			and("${filter}_sid IN ($placeholders)", *sidChunk.toTypedArray())
		}

		for ((field, value) in query.exactMatch) {
			val col = fieldColumns.getValue(field)
			val codes = codedFields[field]
			val lowerCol = prefixColumns[field]
			val marker = filterUnlessSelective(field)
			when {
				// No row stores an unknown value. Bind as Long: `+` strips affinity, and 2 never equals '2'.
				codes != null -> codes[value]?.let { and("$marker$col = ?", it.toLong()) } ?: and("0 = 1")

				// A value never interned gives NULL, which equals nothing.
				field in internedFields -> and("$marker$col = (SELECT id FROM $stringsTableName WHERE value = ?)", value)

				// The NOCASE index serves it; the exact value only filters.
				lowerCol != null -> and("$marker$lowerCol = ? AND $col = ?", asciiLowercase(value), value)

				else -> and("$marker$col = ?", value)
			}
		}

		for ((field, values) in query.anyOf) {
			val col = fieldColumns.getValue(field)
			val codes = codedFields[field]
			val lowerCol = prefixColumns[field]
			val marker = filterUnlessSelective(field)
			val distinct = values.distinct()
			val known: List<Any> = if (codes != null) distinct.mapNotNull { codes[it]?.toLong() } else distinct
			if (known.isEmpty()) {
				// Scoped to nothing, as opposed to unscoped: no row can satisfy it.
				and("0 = 1")
				continue
			}
			if (field in internedFields) {
				and(
					"$marker$col IN (SELECT id FROM $stringsTableName WHERE value IN (${placeholders(distinct.size)}))",
					*distinct.toTypedArray(),
				)
			} else if (lowerCol != null) {
				val lowered = distinct.map(::asciiLowercase).distinct()
				and("$marker$lowerCol IN (${placeholders(lowered.size)})", *lowered.toTypedArray())
				and("$col IN (${placeholders(distinct.size)})", *distinct.toTypedArray())
			} else {
				and("$marker$col IN (${placeholders(known.size)})", *known.toTypedArray())
			}
		}

		for ((field, prefix) in query.prefixMatch) {
			require(field !in codedFields) { "Field $field is stored as codes and has no prefix match" }
			require(field !in internedFields) { "Field $field is interned and has no prefix match" }
			val lowerCol = prefixColumns[field]
			// Prefix-searchable fields match case-insensitively through their NOCASE form;
			// everything else matches the stored value as-is.
			val col = lowerCol ?: fieldColumns.getValue(field)
			val value = if (lowerCol != null) asciiLowercase(prefix) else prefix

			if (value.isEmpty()) {
				// An empty prefix means the field must simply be present.
				and("$filter$col IS NOT NULL")
				continue
			}

			/*
			 * The range bounds are what make this use the column's index: Android overrides LIKE with
			 * ICU's, which SQLite never turns into a range scan, so a bare LIKE scans the whole table
			 * even though the index collates NOCASE. The range already rejects a
			 * literal '_' or '%' substituted for another character -- e.g. prefix "my_f" against a row
			 * "myXfield" -- because that changes the value's ordering, not just what a LIKE wildcard
			 * would match. The escaped LIKE stays as a second guard for the rare case the range alone
			 * is not tight: [exclusiveUpperBound] returns `null` for a prefix with no upper bound, or a
			 * looser bound when its last character carries into an earlier one, and either lets through
			 * a value that only differs from the prefix after the point the range stops constraining it.
			 */
			val upperBound = exclusiveUpperBound(value)
			if (upperBound != null) {
				and("$col >= ? AND $col < ?", value, upperBound)
			} else {
				and("$col >= ?", value)
			}
			and("$col LIKE ? ESCAPE '\\'", "${escapeLikeLiteral(value)}%")
		}

		for ((field, mustExist) in query.presence) {
			val col = fieldColumns.getValue(field)
			if (mustExist) {
				and("$filter$col IS NOT NULL")
			} else {
				and("$filter$col IS NULL")
			}
		}

		return where.toString() to args
	}
}
