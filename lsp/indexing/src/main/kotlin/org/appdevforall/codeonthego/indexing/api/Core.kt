package org.appdevforall.codeonthego.indexing.api

/**
 * Any object that can be stored in an index.
 *
 * The only requirements are a key (for deduplication and point
 * lookups) and a source identifier (for bulk operations when the
 * source changes). An entry is identified by the two together: the
 * same key may appear once in each of several sources.
 *
 * What constitutes a "key" and "source" depends entirely on
 * the consumer:
 * - For Kotlin symbols: key = FQN, source = JAR path or file path
 * - For Android resources: key = resource ID, source = AAR path
 * - For Python symbols: key = qualified name, source = .py file path
 */
interface Indexable {
	/** Identifies the entry within its source. */
	val key: String

	/**
	 * Identifies the origin of this entry.
	 * All entries sharing a [sourceId] can be removed atomically
	 * via [WritableIndex.removeBySource].
	 */
	val sourceId: String
}

/**
 * Describes how to index, serialize, and query a specific type.
 *
 * Acts as the bridge between domain objects and the storage layer.
 * A single index instance is parameterized by one descriptor -
 * different data types get different index instances.
 *
 * @param T The domain type being indexed.
 */
interface IndexDescriptor<T : Indexable> {
	/**
	 * A unique name for this index type. Used as the table name
	 * in persistent storage and the namespace in composite indexes.
	 */
	val name: String

	/**
	 * The fields that should be queryable.
	 * Defines the "schema" for this index type.
	 *
	 * The persistent layer will create SQL columns and indexes
	 * for each declared field.
	 */
	val fields: List<IndexField>

	/**
	 * Extract the queryable field values from an entry.
	 *
	 * The returned map's keys must be a subset of [fields]'s names.
	 * Null values mean the field is not applicable for this entry
	 * (e.g. receiverType is null for a non-extension function).
	 */
	fun fieldValues(entry: T): Map<String, String?>

	/**
	 * Returns the package [entry] makes exist, or `null` if it contributes none.
	 *
	 * An index that is a [PackageTree] records the package and its ancestors for the entry's source.
	 * The default package (`""`) contributes nothing, the same as `null`.
	 */
	fun packageOf(entry: T): String? = null

	/**
	 * Serialize an entry to bytes for persistent storage.
	 *
	 * Use whatever format is appropriate - protobuf, JSON,
	 * custom binary. Called once on insert; the bytes are
	 * stored opaquely.
	 */
	fun serialize(entry: T): ByteArray

	/**
	 * Deserialize bytes back into an entry.
	 * Must be the inverse of [serialize]. A descriptor with [restoredFields] may throw here;
	 * SQLiteIndex calls the four-argument form.
	 */
	fun deserialize(bytes: ByteArray): T

	/**
	 * Fields whose column values [SQLiteIndex][org.appdevforall.codeonthego.indexing.SQLiteIndex] reads
	 * back with each row and passes to the four-argument [deserialize], so [serialize] can leave them
	 * out of the payload. Each must be one of [fields]; a coded one is passed as the value its code
	 * stands for, as [fieldValues] gives it.
	 */
	val restoredFields: List<String>
		get() = emptyList()

	/**
	 * A field whose value most keys start with, such as a member's containing class (ADFA-7485). A row
	 * then stores its key without that prefix, and the key is rebuilt from the field when the row is
	 * read, so the field must be one of [restoredFields]. `null` stores every key whole.
	 */
	val keyPrefixField: String?
		get() = null

	/**
	 * Whether [SQLiteIndex][org.appdevforall.codeonthego.indexing.SQLiteIndex] keeps an SQL index on the
	 * key's hash, for queries by key alone. Without one, such a query scans the table; leave it on
	 * unless no caller looks entries up by key alone.
	 */
	val keyLookups: Boolean
		get() = true

	/**
	 * SQL indexes over several fields, which [SQLiteIndex][org.appdevforall.codeonthego.indexing.SQLiteIndex]
	 * creates besides each field's own. A field that leads one gets no single-column index.
	 * See [CompositeIndex] for the rules each must meet.
	 */
	val compositeIndexes: List<CompositeIndex>
		get() = emptyList()

	/**
	 * Deserialize a stored row: [key] and [sourceId] are the row's (the source id is the one the
	 * caller asked for), and [restored] maps each of [restoredFields] to its column value. The default
	 * ignores them and calls the one-argument overload.
	 */
	fun deserialize(
		bytes: ByteArray,
		key: String,
		sourceId: String,
		restored: Map<String, String?>,
	): T = deserialize(bytes)
}

/**
 * Declares a queryable field on an [IndexDescriptor].
 *
 * @param name              The field name (used in queries and as the column name).
 * @param prefixSearchable  Whether this field supports prefix queries
 *                          (e.g. name prefix for completions). Affects how
 *                          the persistent layer creates SQL indexes.
 * @param selective         Whether matching this field to a value narrows a query to few entries.
 *                          Pass `false` for a field with few distinct values, such as a kind or a
 *                          flag: a match on it then only filters a query that has a selective
 *                          predicate, instead of choosing the SQL index the query is served by.
 *                          It gets no SQL index unless it is prefix-searchable.
 *                          A field that leads a [CompositeIndex] must stay selective, or a query with a
 *                          prefix marks it filter-only and cannot use that index.
 * @param sparse            Whether most entries have no value for this field. Its SQL index then
 *                          leaves out the entries without one (a partial index).
 * @param codes             The integer each value is stored as, for a field with a small fixed set
 *                          of values such as a kind. Queries still name values; a value with no code
 *                          matches nothing, and inserting one fails. A coded field cannot be
 *                          prefix-searchable.
 * @param interned          Whether each distinct value is stored once, in a strings table, and the
 *                          row holds its number: for a long value many entries repeat, such as a
 *                          package or a containing class. Value matches and [Index.distinctValues]
 *                          give the same values, though distinct values may come in another order; an
 *                          interned field has no prefix match and cannot be coded or prefix-searchable.
 */
data class IndexField(
	val name: String,
	val prefixSearchable: Boolean = false,
	val selective: Boolean = true,
	val sparse: Boolean = false,
	val codes: Map<String, Int>? = null,
	val interned: Boolean = false,
)

/**
 * An SQL index over [fields], in order. A prefix-searchable field contributes its case-insensitive (NOCASE) form,
 * so a prefix or exact match on it can use the index after equality on the fields before it.
 *
 * Opening an index rejects a descriptor whose composite index breaks one of these rules:
 * - It has at least two [fields], all declared.
 * - Its leader, the first field, is selective, since a prefix query marks a non-selective field
 *   filter-only and so cannot use the index.
 * - [partialOn] is null or the leader. The leader loses its single-column index, which is safe only
 *   when this index covers every row that one served.
 * - No other composite index has the same [fields]. The SQL name leaves out [partialOn], so they would merge.
 * - No other created index has the same generated SQL name, which joins the field columns with `_`.
 *   SQLite ignores ASCII case in index names, so this check does too. A leader's own index is never created.
 *
 * @param partialOn A field the index is limited to: only rows where it is not NULL. It must be the
 *                  leader. A query uses the index only when it constrains that field to a value.
 */
data class CompositeIndex(
	val fields: List<String>,
	val partialOn: String? = null,
)
