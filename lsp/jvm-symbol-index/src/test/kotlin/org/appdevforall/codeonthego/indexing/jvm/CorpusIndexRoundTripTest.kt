package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.nio.file.Paths

/**
 * Every symbol of a real JAR, written to the symbol index and read back through SQLite, equals the
 * symbol written: the coded, interned and restored columns and the slimmed payload lose nothing
 * between them (ADFA-7485). [PayloadCorpusRoundTripTest] checks the payload alone.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class CorpusIndexRoundTripTest(
	private val corpus: String,
	private val anchor: Class<*>,
) {
	companion object {
		private const val DB_NAME = "corpus_index_round_trip.db"

		@JvmStatic
		@ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
		fun corpora(): List<Array<Any>> =
			listOf(
				arrayOf("kotlin-stdlib", Unit::class.java),
				arrayOf("junit", Test::class.java),
			)
	}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private val index = SQLiteIndex(JvmSymbolDescriptor, context, DB_NAME, JvmSymbolIndex.FORMAT_VERSION)

	@After
	fun tearDown() {
		index.close()
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `every symbol reads back from the index equal to the one written`() =
		runBlocking {
			val scanned = CombinedJarScanner.scan(Paths.get(testClasspathJar(anchor).absolutePath), corpus).toList()
			// A key written twice keeps its last row, as INSERT OR REPLACE does.
			val written = scanned.associateBy { it.key }
			index.insertSource(corpus, "fp", scanned.asFlow())

			val read = index.query(IndexQuery(sourceId = corpus, limit = 0)).toList()

			assertThat(read.size).isGreaterThan(1000)
			val differing = read.filter { it != written[it.key] }
			val first = differing.firstOrNull()
			assertWithMessage("${differing.size} differ; first read ${first}\nwritten ${first?.let { written[it.key] }}")
				.that(differing.size)
				.isEqualTo(0)
			assertThat(read.size).isEqualTo(written.size)
		}

	@Test
	fun `the index has no key index and keeps packages and classes in its strings table`() =
		runBlocking {
			index.insertSource(corpus, "fp", CombinedJarScanner.scan(Paths.get(testClasspathJar(anchor).absolutePath), corpus))
			index.close()

			android.database.sqlite.SQLiteDatabase
				.openDatabase(context.getDatabasePath(DB_NAME).path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
				.use { db ->
					fun strings(sql: String) = db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

					assertThat(strings("SELECT name FROM sqlite_master WHERE type = 'index'")).doesNotContain("idx_jvm_symbols_key")
					assertThat(strings("SELECT DISTINCT typeof(f_package) FROM jvm_symbols")).containsExactly("integer")
					val distinctPackages = strings("SELECT COUNT(DISTINCT f_package) FROM jvm_symbols").single().toInt()
					val stored = strings("SELECT COUNT(*) FROM jvm_symbols_strings").single().toInt()
					assertThat(stored).isAtLeast(distinctPackages)
				}
		}
}
