package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Which SQL index serves each query shape the JVM symbol index issues.
 *
 * Every production query is scoped to the active sources, and without statistics SQLite rates an
 * `IN` list or an equality on any indexed column as good as a range, so these pin that the
 * selective predicate drives the plan and the scope is only a filter.
 */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexQueryPlanTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
	) : Indexable

	private val descriptor =
		object : IndexDescriptor<Entry> {
			override val name = "test_plan"
			override val fields =
				listOf(
					IndexField(NAME, prefixSearchable = true),
					IndexField(PACKAGE),
					IndexField(KIND, selective = false, codes = KIND_CODES),
					IndexField(RECEIVER_TYPE, sparse = true),
					IndexField(CONTAINING_CLASS, sparse = true),
				)

			override fun fieldValues(entry: Entry) = emptyMap<String, String?>()

			override fun serialize(entry: Entry) = "${entry.key}|${entry.sourceId}".toByteArray()

			override fun deserialize(bytes: ByteArray): Entry {
				val parts = String(bytes).split("|")
				return Entry(parts[0], parts[1])
			}
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private val index = SQLiteIndex(descriptor = descriptor, context = context, dbName = DB_NAME, formatVersion = 1)

	/** A scope reaches only sources the index holds, so each source named below gets a row. */
	@Before
	fun seed() =
		runTest {
			index.insertAll(SOURCES.asSequence().map { Entry("com.example.Seed", it) })
		}

	@After
	fun tearDown() {
		index.close()
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `a scoped name prefix query is served by the name index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					prefix(NAME, "get")
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(NAME_INDEX)
	}

	@Test
	fun `a scoped name prefix query restricted to several kinds is served by the name index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					prefix(NAME, "get")
					anyOf(KIND, listOf("CLASS", "INTERFACE"))
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(NAME_INDEX)
	}

	@Test
	fun `a scoped name prefix query restricted to one kind is served by the name index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					prefix(NAME, "get")
					eq(KIND, "CLASS")
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(NAME_INDEX)
	}

	@Test
	fun `a scoped exact name query restricted to one kind is served by the name index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					eq(NAME, "Foo")
					anyOf(KIND, listOf("CLASS"))
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains("$NAME_INDEX (f_name_lower=?)")
	}

	@Test
	fun `scoped distinct packages under a prefix are served by the package index`() {
		val plan =
			index.explainDistinctValues(
				PACKAGE,
				indexQuery {
					prefix(PACKAGE, "com.example")
					sourceIds = SOURCES
					limit = 0
				},
			)

		assertThat(plan).contains(PACKAGE_INDEX)
	}

	@Test
	fun `scoped top-level callables in a package are served by the package index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					eq(PACKAGE, "com.example")
					anyOf(KIND, listOf("FUNCTION", "PROPERTY"))
					notExists(CONTAINING_CLASS)
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(PACKAGE_INDEX)
	}

	@Test
	fun `a scoped key lookup is served by the key index`() {
		val plan =
			index.explainQuery(
				indexQuery {
					key = "com.example.Foo"
					sourceIds = SOURCES
					limit = 1
				},
			)

		assertThat(plan).contains(KEY_INDEX)
	}

	@Test
	fun `a query scoped by source alone is served by the primary key`() {
		val plan = index.explainQuery(indexQuery { sourceIds = SOURCES })

		assertThat(plan).contains(PRIMARY_KEY_INDEX)
	}

	@Test
	fun `a scoped empty-prefix query restricted to kinds is served by the primary key`() {
		val plan =
			index.explainQuery(
				indexQuery {
					prefix(NAME, "")
					anyOf(KIND, listOf("CLASS", "INTERFACE"))
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(PRIMARY_KEY_INDEX)
		assertThat(plan).doesNotContain(KIND_INDEX)
	}

	@Test
	fun `a scoped empty-prefix top-level query restricted to kinds is served by the primary key`() {
		val plan =
			index.explainQuery(
				indexQuery {
					prefix(NAME, "")
					anyOf(KIND, listOf("FUNCTION", "PROPERTY"))
					notExists(CONTAINING_CLASS)
					sourceIds = SOURCES
				},
			)

		assertThat(plan).contains(PRIMARY_KEY_INDEX)
	}

	@Test
	fun `scoped receiver and member lookups are served by their partial indexes`() {
		val receiver =
			index.explainQuery(
				indexQuery {
					eq(RECEIVER_TYPE, "kotlin/String")
					sourceIds = SOURCES
				},
			)
		val members =
			index.explainQuery(
				indexQuery {
					eq(CONTAINING_CLASS, "com/example/Foo")
					sourceIds = SOURCES
				},
			)

		assertThat(receiver).contains(RECEIVER_INDEX)
		assertThat(members).contains(CONTAINING_CLASS_INDEX)
	}

	@Test
	fun `scoped names of extensions on a receiver are served by the receiver index`() {
		val plan =
			index.explainDistinctValues(
				NAME,
				indexQuery {
					eq(RECEIVER_TYPE, "kotlin/String")
					sourceIds = SOURCES
					limit = 0
				},
			)

		assertThat(plan).contains(RECEIVER_INDEX)
	}

	@Test
	fun `no index is kept on the kind or the exact name, and the sparse ones are partial`() {
		assertThat(rawStrings("SELECT name FROM sqlite_master WHERE type = 'index'")).containsNoneOf(KIND_INDEX, "idx_test_plan_f_name")
		assertThat(rawStrings("SELECT sql FROM sqlite_master WHERE name = '$RECEIVER_INDEX'").single())
			.contains("WHERE f_receiverType IS NOT NULL")
	}

	@Test
	fun `optimize collects planner statistics for the table's indexes`() =
		runTest {
			index.insertAll((0 until 10).asSequence().map { Entry("com.example.Foo$it", "/libs/lib$it.jar") })

			index.optimize()

			assertThat(indexesWithStatistics()).containsAtLeast(KEY_INDEX, NAME_INDEX, PACKAGE_INDEX)
		}

	/** Reads `sqlite_stat1` over a second connection, since the index exposes no statistics. */
	private fun indexesWithStatistics(): List<String> {
		val path = context.getDatabasePath(DB_NAME).path
		return SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
			val hasStatTable =
				db.rawQuery("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_stat1'", null).use { it.moveToFirst() }
			if (!hasStatTable) {
				return@use emptyList()
			}
			db.rawQuery("SELECT idx FROM sqlite_stat1 WHERE tbl = 'test_plan'", null).use { cursor ->
				buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
			}
		}
	}

	private fun rawStrings(sql: String): List<String> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
			db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
		}

	private companion object {
		const val DB_NAME = "plan_test.db"

		const val NAME = "name"
		const val PACKAGE = "package"
		const val KIND = "kind"
		const val CONTAINING_CLASS = "containingClass"
		const val RECEIVER_TYPE = "receiverType"

		const val NAME_INDEX = "idx_test_plan_f_name_lower"
		const val PACKAGE_INDEX = "idx_test_plan_f_package"
		const val KEY_INDEX = "idx_test_plan_key"
		const val PRIMARY_KEY_INDEX = "sqlite_autoindex_test_plan_1"
		const val KIND_INDEX = "idx_test_plan_f_kind"
		const val RECEIVER_INDEX = "idx_test_plan_f_receiverType"
		const val CONTAINING_CLASS_INDEX = "idx_test_plan_f_containingClass"

		val KIND_CODES = mapOf("CLASS" to 1, "INTERFACE" to 2, "FUNCTION" to 3, "PROPERTY" to 4)

		val SOURCES = (0 until 300).map { "/libs/lib$it.jar" }
	}
}
