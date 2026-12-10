package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.CompositeIndex
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Composite and partial SQL indexes (ADFA-7439): a flag field that leads a partial (flag, name) index.
 */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexCompositeIndexTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val flag: String?,
	) : Indexable

	private fun descriptorOf(
		flagSelective: Boolean = true,
		composite: List<CompositeIndex> = listOf(CompositeIndex(listOf(FLAG, NAME), partialOn = FLAG)),
		extraFields: List<IndexField> = emptyList(),
	) = object : IndexDescriptor<Entry> {
		override val name = TABLE
		override val fields =
			listOf(
				IndexField(NAME, prefixSearchable = true),
				IndexField(FLAG, selective = flagSelective, sparse = true, codes = FLAG_CODES),
			) + extraFields
		override val compositeIndexes = composite

		override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name, FLAG to entry.flag)

		override fun serialize(entry: Entry) = "${entry.key}|${entry.sourceId}|${entry.name}|${entry.flag.orEmpty()}".toByteArray()

		override fun deserialize(bytes: ByteArray): Entry {
			val parts = String(bytes).split("|")
			return Entry(parts[0], parts[1], parts[2], parts[3].ifEmpty { null })
		}
	}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private var index: SQLiteIndex<Entry>? = null

	private fun open(descriptor: IndexDescriptor<Entry> = descriptorOf()): SQLiteIndex<Entry> =
		SQLiteIndex(descriptor = descriptor, context = context, dbName = DB_NAME, formatVersion = 1).also { index = it }

	@After
	fun tearDown() {
		index?.close()
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `the composite index is partial and replaces the flag's own index`() {
		open()

		val names = rawStrings("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = '$TABLE'")
		assertThat(names).contains(COMPOSITE_INDEX)
		assertThat(names).contains(NAME_INDEX)
		assertThat(names).doesNotContain("idx_${TABLE}_f_flag")
		assertThat(rawStrings("SELECT sql FROM sqlite_master WHERE name = '$COMPOSITE_INDEX'").single())
			.endsWith("WHERE f_flag IS NOT NULL")
	}

	@Test
	fun `a flag and a prefix use the composite index`() {
		val plan =
			open().explainQuery(
				indexQuery {
					eq(FLAG, "A")
					prefix(NAME, "ab")
					limit = 300
				},
			)

		assertThat(plan).contains(COMPOSITE_INDEX)
	}

	@Test
	fun `a flag and an exact name use the composite index`() {
		val plan =
			open().explainQuery(
				indexQuery {
					eq(FLAG, "A")
					eq(NAME, "abc")
					limit = 300
				},
			)

		assertThat(plan).contains(COMPOSITE_INDEX)
	}

	@Test
	fun `a composite index led by a non-selective field fails`() {
		val error = failureOf(descriptorOf(flagSelective = false))
		assertThat(error).contains("non-selective")
		assertThat(error).contains("[$FLAG, $NAME]")
	}

	@Test
	fun `a composite index partial on a field other than its leader fails`() {
		val error = failureOf(descriptorOf(composite = listOf(CompositeIndex(listOf(NAME, FLAG), partialOn = FLAG))))
		assertThat(error).contains("not its leader")
		assertThat(error).contains("[$NAME, $FLAG]")
	}

	@Test
	fun `two composite indexes with the same fields fail`() {
		val error =
			failureOf(
				descriptorOf(
					composite =
						listOf(
							CompositeIndex(listOf(FLAG, NAME), partialOn = FLAG),
							CompositeIndex(listOf(FLAG, NAME)),
						),
				),
			)
		assertThat(error).contains("declared twice")
		assertThat(error).contains("[$FLAG, $NAME]")
	}

	@Test
	fun `two field indexes with the same generated name fail`() {
		// NAME's NOCASE index is named idx_T_f_name_lower, the same as an index on the field name_lower.
		val error = failureOf(descriptorOf(extraFields = listOf(IndexField("${NAME}_lower"))))
		assertThat(error).contains("same index name")
	}

	@Test
	fun `a composite index with fewer than two fields fails`() {
		val error = failureOf(descriptorOf(composite = listOf(CompositeIndex(listOf(FLAG)))))
		assertThat(error).contains("two fields")
		assertThat(error).contains("[$FLAG]")
	}

	@Test
	fun `a composite index partial on a field it does not hold fails`() {
		val error = failureOf(descriptorOf(composite = listOf(CompositeIndex(listOf(FLAG, NAME), partialOn = "other"))))
		assertThat(error).contains("does not hold")
		assertThat(error).contains("[$FLAG, $NAME]")
	}

	@Test
	fun `the composite index is still chosen after optimize`() =
		runTest {
			val index = open()
			index.insertAll(
				(0 until 200).asSequence().map { Entry("k$it", "/a.jar", "name$it", if (it % 5 == 0) "A" else null) },
			)

			index.optimize()

			val plan =
				index.explainQuery(
					indexQuery {
						eq(FLAG, "A")
						prefix(NAME, "na")
						limit = 300
					},
				)
			assertThat(plan).contains(COMPOSITE_INDEX)
		}

	@Test
	fun `a flag and a prefix return rows in name order`() =
		runTest {
			val index = open()
			val names = listOf("abZ", "abc", "Abb", "abA", "abd", "abB")
			index.insertAll(names.asSequence().mapIndexed { i, n -> Entry("k$i", "/a.jar", n, "A") })
			index.insertAll(sequenceOf(Entry("other", "/a.jar", "abOther", null)))

			val read =
				index
					.query(
						indexQuery {
							eq(FLAG, "A")
							prefix(NAME, "ab")
							limit = 300
						},
					).map { it.name }
					.toList()

			assertThat(read).containsExactlyElementsIn(names)
			assertThat(read.map { it.lowercase() }).isInOrder()
		}

	@Test
	fun `a composite index partial on a prefix-searchable leader serves a prefix query`() {
		val composite = "idx_${TABLE}_f_name_lower_f_flag"
		val plan =
			open(descriptorOf(composite = listOf(CompositeIndex(listOf(NAME, FLAG), partialOn = NAME)))).explainQuery(
				indexQuery {
					prefix(NAME, "ab")
					limit = 300
				},
			)

		assertThat(plan).contains(composite)
		assertThat(rawStrings("SELECT sql FROM sqlite_master WHERE name = '$composite'").single())
			.endsWith("WHERE f_name COLLATE NOCASE IS NOT NULL")
	}

	@Test
	fun `a composite index whose name another index already has fails`() {
		// The field flag_f_name_lower gets the index idx_<table>_f_flag_f_name_lower, the composite's name.
		val error = failureOf(descriptorOf(extraFields = listOf(IndexField("${FLAG}_f_${NAME}_lower"))))
		assertThat(error).contains("same name")
		assertThat(error).contains("[$FLAG, $NAME]")
	}

	@Test
	fun `a composite index whose name differs from another index only in case fails`() {
		// SQLite treats idx_<table>_f_FLAG_f_name_lower and idx_<table>_f_flag_f_name_lower as one name.
		val error = failureOf(descriptorOf(extraFields = listOf(IndexField("FLAG_f_${NAME}_lower"))))
		assertThat(error).contains("same name")
		assertThat(error).contains("[$FLAG, $NAME]")
	}

	@Test
	fun `a composite leader's own index name does not clash, because that index is never created`() {
		// The field flag_f_name_lower would get the composite's name, but it leads its own composite instead.
		val clashing = "${FLAG}_f_${NAME}_lower"
		open(
			descriptorOf(
				composite =
					listOf(
						CompositeIndex(listOf(FLAG, NAME), partialOn = FLAG),
						CompositeIndex(listOf(clashing, NAME)),
					),
				extraFields = listOf(IndexField(clashing)),
			),
		)
		assertThat(rawStrings("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = '$TABLE'"))
			.containsAtLeast(COMPOSITE_INDEX, "${COMPOSITE_INDEX}_f_${NAME}_lower")
	}

	@Test
	fun `a composite index on an undeclared field fails`() {
		assertThrows(IllegalArgumentException::class.java) {
			open(descriptorOf(composite = listOf(CompositeIndex(listOf(FLAG, "missing")))))
		}
	}

	/** The message of the failure opening [descriptor] causes; every failure also names the table. */
	private fun failureOf(descriptor: IndexDescriptor<Entry>): String {
		val error = assertThrows(IllegalArgumentException::class.java) { open(descriptor) }
		assertThat(error.message).contains(TABLE)
		return error.message.orEmpty()
	}

	private fun rawStrings(sql: String): List<String> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
			db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
		}

	private companion object {
		const val DB_NAME = "composite_test.db"
		const val TABLE = "test_composite"

		const val NAME = "name"
		const val FLAG = "flag"

		const val COMPOSITE_INDEX = "idx_${TABLE}_f_flag_f_name_lower"
		const val NAME_INDEX = "idx_${TABLE}_f_name_lower"

		val FLAG_CODES = mapOf("A" to 1, "B" to 2)
	}
}
