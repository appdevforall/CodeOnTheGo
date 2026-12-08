package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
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

/** ADFA-7485: an interned field stores each value once and answers queries as a plain one does. */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexInternedFieldTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val pkg: String,
		val owner: String? = null,
		val kind: String = "CLASS",
	) : Indexable

	private val descriptor =
		object : IndexDescriptor<Entry> {
			override val name = TABLE
			override val fields =
				listOf(
					IndexField(PKG, interned = true),
					IndexField(OWNER, sparse = true, interned = true),
					IndexField(KIND, selective = false, codes = mapOf("CLASS" to 1, "FUNCTION" to 2)),
				)
			override val restoredFields = listOf(PKG, OWNER, KIND)

			override fun fieldValues(entry: Entry) = mapOf(PKG to entry.pkg, OWNER to entry.owner, KIND to entry.kind)

			override fun serialize(entry: Entry) = ByteArray(0)

			override fun deserialize(bytes: ByteArray): Entry = throw UnsupportedOperationException("needs its columns")

			override fun deserialize(
				bytes: ByteArray,
				key: String,
				sourceId: String,
				restored: Map<String, String?>,
			) = Entry(key, sourceId, restored.getValue(PKG)!!, restored.getValue(OWNER), restored.getValue(KIND)!!)
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open() = SQLiteIndex(descriptor = descriptor, context = context, dbName = DB_NAME, formatVersion = 1)

	private val entries =
		listOf(
			Entry("a/A", JAR, "a"),
			Entry("a/A#f", JAR, "a", owner = "a/A", kind = "FUNCTION"),
			Entry("a/A#g", JAR, "a", owner = "a/A", kind = "FUNCTION"),
			Entry("b/B", JAR, "b"),
			Entry("b/B#h", JAR, "b", owner = "b/B", kind = "FUNCTION"),
		)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `each value is stored once and rows hold its number`() =
		runTest {
			open().use { index -> entries.forEach { index.insert(it) } }

			assertThat(strings("SELECT value FROM ${TABLE}_strings")).containsExactly("a", "b", "a/A", "b/B")
			assertThat(strings("SELECT DISTINCT typeof(f_$PKG) FROM $TABLE")).containsExactly("integer")
		}

	@Test
	fun `rows read back with their values`() =
		runTest {
			open().use { index ->
				entries.forEach { index.insert(it) }

				assertThat(index.query(IndexQuery.bySource(JAR)).toList()).containsExactlyElementsIn(entries)
			}
		}

	@Test
	fun `value matches find the rows a plain field would`() =
		runTest {
			open().use { index ->
				entries.forEach { index.insert(it) }

				fun keys(query: IndexQuery) = index.query(query).map { it.key }.toList()

				assertThat(keys(indexQuery { eq(PKG, "a") })).containsExactly("a/A", "a/A#f", "a/A#g")
				assertThat(keys(indexQuery { eq(OWNER, "b/B") })).containsExactly("b/B#h")
				assertThat(keys(indexQuery { eq(PKG, "never") })).isEmpty()
				assertThat(keys(indexQuery { anyOf(PKG, listOf("never", "b")) })).containsExactly("b/B", "b/B#h")
				assertThat(keys(indexQuery { anyOf(PKG, listOf("never")) })).isEmpty()
				assertThat(
					keys(
						indexQuery {
							eq(PKG, "a")
							notExists(OWNER)
						},
					),
				).containsExactly("a/A")
			}
		}

	@Test
	fun `distinct values are the values, not their numbers`() =
		runTest {
			open().use { index ->
				entries.forEach { index.insert(it) }

				assertThat(index.distinctValues(PKG, IndexQuery()).toList()).containsExactly("a", "b")
				assertThat(index.distinctValues(OWNER, IndexQuery()).toList()).containsExactly("a/A", "b/B")
				assertThat(index.distinctValues(PKG, IndexQuery(limit = 1)).toList()).hasSize(1)
			}
		}

	@Test
	fun `value matches and distinct values are served by the field's index`() {
		open().use { index ->
			assertThat(index.explainQuery(indexQuery { eq(PKG, "a") })).contains("idx_${TABLE}_f_$PKG")
			assertThat(index.explainQuery(indexQuery { eq(OWNER, "a/A") })).contains("idx_${TABLE}_f_$OWNER")
			assertThat(index.explainQuery(indexQuery { anyOf(PKG, listOf("a", "b")) })).contains("idx_${TABLE}_f_$PKG")
			assertThat(index.explainDistinctValues(PKG, IndexQuery())).contains("idx_${TABLE}_f_$PKG")
		}
	}

	@Test
	fun `a value first interned in a failed batch is interned again by the next one`() =
		runTest {
			open().use { index ->
				val failure = runCatching { index.insert(Entry("c/C", JAR, "c", kind = "UNKNOWN")) }.exceptionOrNull()
				assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)

				index.insert(Entry("c/C", JAR, "c"))

				assertThat(index.query(indexQuery { eq(PKG, "c") }).toList()).containsExactly(Entry("c/C", JAR, "c"))
			}
		}

	@Test
	fun `clear forgets the values, and a value interned before it is interned again`() =
		runTest {
			open().use { index ->
				entries.forEach { index.insert(it) }
				index.clear()
				index.insert(Entry("d/D", JAR, "d"))
				index.insert(Entry("a/Z", JAR, "a"))

				assertThat(index.query(IndexQuery.bySource(JAR)).toList())
					.containsExactly(Entry("d/D", JAR, "d"), Entry("a/Z", JAR, "a"))
			}
			assertThat(strings("SELECT value FROM ${TABLE}_strings")).containsExactly("d", "a")
		}

	@Test
	fun `a value interned by an earlier batch is reused, not stored again`() =
		runTest {
			open().use { index ->
				index.insert(Entry("a/A", JAR, "a"))
				index.insert(Entry("a/B", JAR, "a"))

				assertThat(index.query(indexQuery { eq(PKG, "a") }).map { it.key }.toList()).containsExactly("a/A", "a/B")
			}
			assertThat(strings("SELECT value FROM ${TABLE}_strings")).containsExactly("a")
		}

	@Test
	fun `a prefix match on an interned field is rejected`() {
		open().use { index ->
			assertThrows(IllegalArgumentException::class.java) { index.query(indexQuery { prefix(PKG, "a") }) }
		}
	}

	@Test
	fun `an interned field cannot also be coded or prefix-searchable`() {
		fun descriptorWith(field: IndexField) =
			object : IndexDescriptor<Entry> by descriptor {
				override val fields = listOf(field)
				override val restoredFields = emptyList<String>()
			}
		for (field in listOf(
			IndexField(PKG, interned = true, prefixSearchable = true),
			IndexField(PKG, interned = true, codes = mapOf("a" to 1)),
		)) {
			assertThrows(IllegalArgumentException::class.java) {
				SQLiteIndex(descriptor = descriptorWith(field), context = context, dbName = null, formatVersion = 1)
			}
		}
	}

	private fun strings(sql: String): List<String> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
			db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
		}

	private companion object {
		const val DB_NAME = "interned_field_test.db"
		const val TABLE = "test_interned"
		const val PKG = "pkg"
		const val OWNER = "owner"
		const val KIND = "kind"
		const val JAR = "/libs/a.jar"
	}
}
