package org.appdevforall.codeonthego.indexing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The symbol index on our SQLite (ADFA-7451). The unit tests run on Robolectric's SQLite, because the
 * desktop JVM can't load requery's library, so this checks on a phone what they can't: the settings
 * each index connection takes, and a write, re-index, query and optimize under requery.
 */
@RunWith(AndroidJUnit4::class)
class SQLiteIndexOnRequeryTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
	) : Indexable

	private val descriptor =
		object : IndexDescriptor<Entry> {
			override val name = "requery_test"
			override val fields = listOf(IndexField(NAME, prefixSearchable = true))

			override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name)

			override fun serialize(entry: Entry) = "${entry.key}|${entry.sourceId}|${entry.name}".toByteArray()

			override fun deserialize(bytes: ByteArray): Entry {
				val (key, sourceId, name) = String(bytes).split("|")
				return Entry(key, sourceId, name)
			}
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open() =
		SQLiteIndex(
			descriptor = descriptor,
			context = context,
			dbName = DB_NAME,
			formatVersion = 1,
			writeSettings = IndexWriteSettings.BULK,
		)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun theWritingConnectionTakesItsSettings() =
		runBlocking {
			open().use {
				assertEquals("4096", it.writerPragma("page_size"))
				assertEquals("wal", it.writerPragma("journal_mode"))
				// Our build has secure delete on by default; every index turns it off (ADFA-7448)
				assertEquals("0", it.writerPragma("secure_delete"))
				assertEquals("10000", it.writerPragma("wal_autocheckpoint"))
				assertEquals("-8000", it.writerPragma("cache_size"))
			}
		}

	@Test
	fun aSourceIsWrittenReindexedAndQueried() =
		runBlocking {
			open().use { index ->
				index.insertSource(JAR, "v1", flow { repeat(ROWS) { emit(Entry("k$it", JAR, "Name$it")) } })
				assertEquals(ROWS, index.size())

				// A re-index that drops every other entry leaves only the ones it wrote
				index.insertSource(JAR, "v2", flow { for (i in 0 until ROWS step 2) emit(Entry("k$i", JAR, "Name$i")) })
				assertEquals(ROWS / 2, index.size())
				assertEquals(listOf("k10"), index.query(indexQuery { eq(NAME, "Name10") }).map { it.key }.toList())
				assertEquals(0, index.query(indexQuery { eq(NAME, "Name11") }).count())
				assertEquals(56, index.query(indexQuery { prefix(NAME, "name10") }).count())

				index.optimize()
				assertEquals(ROWS / 2, index.query(IndexQuery.bySource(JAR)).count())
			}
		}

	private companion object {
		const val DB_NAME = "sqlite_index_requery_test.db"
		const val NAME = "name"
		const val JAR = "/libs/a.jar"
		const val ROWS = 5000
	}
}
