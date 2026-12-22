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
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ADFA-7485: a coded field can be restored from its column, and a descriptor that never looks rows
 * up by key alone can do without the key index.
 */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexRestoredCodedFieldTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val kind: String,
		val receiver: String? = null,
	) : Indexable

	private fun descriptor(keyLookups: Boolean) =
		object : IndexDescriptor<Entry> {
			override val name = TABLE
			override val fields =
				listOf(
					IndexField(NAME, prefixSearchable = true),
					IndexField(KIND, selective = false, codes = mapOf("CLASS" to 1, "FUNCTION" to 2)),
					IndexField(RECEIVER, sparse = true),
				)
			override val restoredFields = listOf(NAME, KIND, RECEIVER)
			override val keyLookups = keyLookups

			override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name, KIND to entry.kind, RECEIVER to entry.receiver)

			// Every field comes back from its column, so the payload holds nothing.
			override fun serialize(entry: Entry) = ByteArray(0)

			override fun deserialize(bytes: ByteArray): Entry = throw UnsupportedOperationException("needs its columns")

			override fun deserialize(
				bytes: ByteArray,
				key: String,
				sourceId: String,
				restored: Map<String, String?>,
			) = Entry(key, sourceId, restored.getValue(NAME)!!, restored.getValue(KIND)!!, restored.getValue(RECEIVER))
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open(keyLookups: Boolean) =
		SQLiteIndex(descriptor = descriptor(keyLookups), context = context, dbName = DB_NAME, formatVersion = 1)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `a restored coded field comes back as its value, not its code`() =
		runTest {
			val function = Entry("k1", JAR, "foo", kind = "FUNCTION", receiver = "Bar")
			val klass = Entry("k2", JAR, "Foo", kind = "CLASS")
			open(keyLookups = true).use {
				it.insert(function)
				it.insert(klass)

				assertThat(it.query(IndexQuery.bySource(JAR)).toList()).containsExactly(function, klass)
			}
		}

	@Test
	fun `with key lookups the key index is created`() =
		runTest {
			open(keyLookups = true).use { it.insert(Entry("k1", JAR, "Foo", kind = "CLASS")) }

			assertThat(indexes()).contains(KEY_INDEX)
		}

	@Test
	fun `without key lookups no key index is created, and a lookup by key still finds the row`() =
		runTest {
			val entry = Entry("k1", JAR, "Foo", kind = "CLASS")
			open(keyLookups = false).use {
				it.insert(entry)

				assertThat(it.get("k1")).isEqualTo(entry)
			}
			assertThat(indexes()).doesNotContain(KEY_INDEX)
		}

	@Test
	fun `without key lookups a source-scoped key lookup is served by the primary key`() =
		runTest {
			open(keyLookups = false).use {
				it.insert(Entry("k1", JAR, "Foo", kind = "CLASS"))

				val plan = it.explainQuery(IndexQuery(key = "k1", sourceId = JAR))
				assertThat(plan).contains("_sid=? AND _khash=?")
				assertThat(plan).doesNotContain("SCAN")
			}
		}

	private fun indexes(): List<String> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
			db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = ?", arrayOf(TABLE)).use { c ->
				buildList { while (c.moveToNext()) add(c.getString(0)) }
			}
		}

	private companion object {
		const val DB_NAME = "restored_coded_field_test.db"
		const val TABLE = "test_restored"
		const val KEY_INDEX = "idx_test_restored_key"
		const val NAME = "name"
		const val KIND = "kind"
		const val RECEIVER = "receiver"
		const val JAR = "/libs/a.jar"
	}
}
