package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** ADFA-7436's storage: integer source numbers, restored columns, coded and sparse fields. */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexSlimSchemaTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val kind: String = "CLASS",
		val receiver: String? = null,
	) : Indexable

	private val descriptor =
		object : IndexDescriptor<Entry> {
			override val name = "test_slim"
			override val fields =
				listOf(
					IndexField(NAME, prefixSearchable = true),
					IndexField(KIND, selective = false, codes = mapOf("CLASS" to 1, "FUNCTION" to 2)),
					IndexField(RECEIVER, sparse = true),
				)
			override val restoredFields = listOf(NAME)

			override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name, KIND to entry.kind, RECEIVER to entry.receiver)

			// The payload holds only what no column restores.
			override fun serialize(entry: Entry) = "${entry.kind}|${entry.receiver.orEmpty()}".toByteArray()

			override fun deserialize(bytes: ByteArray): Entry = throw UnsupportedOperationException("needs its columns")

			override fun deserialize(
				bytes: ByteArray,
				key: String,
				sourceId: String,
				restored: Map<String, String?>,
			): Entry {
				val (kind, receiver) = String(bytes).split("|")
				return Entry(key, sourceId, checkNotNull(restored[NAME]), kind, receiver.ifEmpty { null })
			}
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open(batchSize: Int = IndexWriteSettings.DEFAULT_BATCH_SIZE) =
		SQLiteIndex(
			descriptor = descriptor,
			context = context,
			dbName = DB_NAME,
			formatVersion = 1,
			writeSettings = IndexWriteSettings(batchSize = batchSize),
		)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `rows hold the source number and the sources table maps it to the source id`() =
		runTest {
			open().use { it.insert(Entry("k1", JAR_A, "Foo")) }

			for (table in listOf("test_slim", "test_slim_packages")) {
				assertThat(columns(table)).contains("_sid")
				assertThat(columns(table)).doesNotContain("_source_id")
			}
			assertThat(strings("SELECT typeof(_sid) FROM test_slim")).containsExactly("integer")
			assertThat(strings("SELECT _source_id FROM test_slim_sources")).containsExactly(JAR_A)
		}

	@Test
	fun `an entry is rebuilt from its key, its source and its restored columns`() =
		runTest {
			val entry = Entry("k1", JAR_A, "Foo", kind = "FUNCTION", receiver = "Bar")
			open().use {
				it.insert(entry)

				assertThat(it.query(IndexQuery.bySource(JAR_A)).toList()).containsExactly(entry)
				assertThat(it.get("k1")).isEqualTo(entry)
			}
		}

	@Test
	fun `a removed source's number is never reused`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo"))
				val first = sidOf(JAR_A)
				it.removeBySource(JAR_A)
				it.insert(Entry("k1", JAR_B, "Foo"))

				assertThat(sidOf(JAR_B)).isGreaterThan(first)
			}
		}

	@Test
	fun `a source removed and added again is still found after reopening`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo"))
				it.insert(Entry("k2", JAR_A, "Bar"))
				it.removeBySource(JAR_A)
				it.insert(Entry("k3", JAR_A, "Baz"))
				it.insert(Entry("k4", JAR_A, "Qux"))
			}

			open().use {
				assertThat(it.query(IndexQuery.bySource(JAR_A)).map { e -> e.key }.toList()).containsExactly("k3", "k4")

				it.insert(Entry("k5", JAR_A, "Quux"))

				assertThat(it.query(IndexQuery.bySource(JAR_A)).map { e -> e.key }.toList()).containsExactly("k3", "k4", "k5")
			}
		}

	@Test
	fun `a source added again after clear is still found after reopening`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo"))
				it.insert(Entry("k2", JAR_A, "Bar"))
				it.clear()
				it.insert(Entry("k3", JAR_A, "Baz"))
				it.insert(Entry("k4", JAR_A, "Qux"))
			}

			open().use {
				assertThat(it.query(IndexQuery.bySource(JAR_A)).map { e -> e.key }.toList()).containsExactly("k3", "k4")

				it.insert(Entry("k5", JAR_A, "Quux"))

				assertThat(it.query(IndexQuery.bySource(JAR_A)).map { e -> e.key }.toList()).containsExactly("k3", "k4", "k5")
			}
		}

	@Test
	fun `removing more sources than one DELETE chunk removes them all`() =
		runTest {
			val sources = (1..1000).map { "/libs/many$it.jar" }
			open().use {
				it.insertAll(sources.asSequence().map { source -> Entry("k", source, "Foo") })
				assertThat(strings("SELECT COUNT(*) FROM test_slim_sources")).containsExactly("1000")

				it.removeBySources(sources)

				assertThat(it.query(IndexQuery()).toList()).isEmpty()
				assertThat(it.sourceFingerprints()).isEmpty()
				assertThat(strings("SELECT COUNT(*) FROM test_slim_sources")).containsExactly("0")
			}
		}

	@Test
	fun `a pass whose source is removed part-way fails and writes no more rows`() =
		runTest {
			open(batchSize = 1).use { index ->
				val entries =
					flow {
						emit(Entry("k1", JAR_A, "Foo"))
						index.removeBySource(JAR_A)
						emit(Entry("k2", JAR_A, "Bar"))
					}

				val failure = runCatching { index.insertSource(JAR_A, "fp", entries) }.exceptionOrNull()

				assertThat(failure).isInstanceOf(IllegalStateException::class.java)
				assertThat(failure).hasMessageThat().contains("removed during its pass")
				assertThat(index.size()).isEqualTo(0)
			}
		}

	@Test
	fun `a source whose pass has not completed is left out of the fingerprint list`() =
		runTest {
			open(batchSize = 1).use { index ->
				val failing =
					flow {
						emit(Entry("k1", JAR_A, "Foo"))
						throw IOException("corrupt JAR")
					}
				runCatching { index.insertSource(JAR_A, "fpA", failing) }
				index.insertSource(JAR_B, "fpB", flowOf(Entry("k1", JAR_B, "Foo")))

				assertThat(index.sourceFingerprints()).containsExactly(JAR_B, "fpB")
				assertThat(index.containsSource(JAR_A)).isTrue()
			}
		}

	@Test
	fun `a scope that reaches no indexed source matches nothing`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo"))

				assertThat(it.query(IndexQuery(sourceIds = listOf("/none.jar"))).toList()).isEmpty()
				assertThat(it.query(IndexQuery(sourceId = JAR_A, sourceIds = listOf(JAR_B))).toList()).isEmpty()
			}
		}

	@Test
	fun `a coded field is stored as its integer code and read back as its value`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo", kind = "FUNCTION"))

				assertThat(strings("SELECT typeof(f_kind) || ':' || f_kind FROM test_slim")).containsExactly("integer:2")
				assertThat(it.query(indexQuery { eq(KIND, "FUNCTION") }).toList()).hasSize(1)
				assertThat(it.query(indexQuery { eq(KIND, "UNKNOWN") }).toList()).isEmpty()
				assertThat(it.query(indexQuery { anyOf(KIND, listOf("UNKNOWN", "FUNCTION")) }).toList()).hasSize(1)
				assertThat(it.distinctValues(KIND, IndexQuery()).toList()).containsExactly("FUNCTION")
			}
		}

	@Test
	fun `a kind filter beside a selective predicate matches the stored code`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo", kind = "FUNCTION"))

				assertThat(
					it
						.query(
							indexQuery {
								prefix(NAME, "fo")
								eq(KIND, "FUNCTION")
							},
						).toList(),
				).hasSize(1)
			}
		}

	@Test
	fun `inserting a value a coded field has no code for fails`() =
		runTest {
			open().use {
				val failure = runCatching { it.insert(Entry("k1", JAR_A, "Foo", kind = "UNKNOWN")) }.exceptionOrNull()

				assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
				assertThat(it.size()).isEqualTo(0)
			}
		}

	@Test
	fun `an exact name match is case-sensitive`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo"))
				it.insert(Entry("k2", JAR_A, "foo"))

				assertThat(it.query(indexQuery { eq(NAME, "Foo") }).map { e -> e.key }.toList()).containsExactly("k1")
			}
		}

	@Test
	fun `a prefix match on a coded field is rejected`() {
		open().use { index ->
			assertThrows(IllegalArgumentException::class.java) { index.query(indexQuery { prefix(KIND, "F") }) }
		}
	}

	/** A second connection; read-write, so it opens whether or not the WAL files exist. */
	private fun <R> raw(block: (SQLiteDatabase) -> R): R =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use(block)

	private fun strings(sql: String): List<String> =
		raw { db -> db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } }

	private fun columns(table: String): List<String> =
		raw { db -> db.rawQuery("PRAGMA table_info($table)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } } }

	private fun sidOf(sourceId: String): Long =
		raw { db ->
			db.rawQuery("SELECT _sid FROM test_slim_sources WHERE _source_id = ?", arrayOf(sourceId)).use { c ->
				check(c.moveToFirst()) { "No sources row for $sourceId" }
				c.getLong(0)
			}
		}

	private companion object {
		const val DB_NAME = "slim_schema_test.db"
		const val NAME = "name"
		const val KIND = "kind"
		const val RECEIVER = "receiver"
		const val JAR_A = "/libs/a.jar"
		const val JAR_B = "/libs/b.jar"
	}
}
