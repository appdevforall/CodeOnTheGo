package org.appdevforall.sqlitedebugger.engine

import android.content.ContentProvider
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With providers that call [ContentArrays] as the app's do once the Gradle plugin has rewritten them (its ContentArrayRewriterTest). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33])
class ContentArrayReaderTest {
	private val uri = Uri.parse("content://a/user")
	private val bytes = byteArrayOf(1)
	private val stored = mutableListOf<String>()

	/** Runs where a statement would pause, with the array and the number of the statement. */
	private var pause: (StatementArray?, Int) -> Unit = { _, _ -> }

	private fun text(values: ContentValues?) =
		values
			?.keySet()
			?.sorted()
			?.joinToString(",") { key -> "$key=" + values.get(key).let { if (it is ByteArray) it.toList() else it } }

	private open inner class Provider : ContentProvider() {
		override fun insert(
			uri: Uri,
			values: ContentValues?,
		): Uri {
			val place = stored.size
			// Before the provider can change what it was given
			stored += "insert " + text(values)
			pause(ContentArrayReader.current(), place)
			return Uri.withAppendedPath(uri, "${100 + place}")
		}

		override fun update(
			uri: Uri,
			values: ContentValues?,
			selection: String?,
			selectionArgs: Array<String>?,
		): Int {
			val place = stored.size
			stored += "update ${text(values)} WHERE $selection ${selectionArgs?.toList()}"
			pause(ContentArrayReader.current(), place)
			return 1
		}

		override fun delete(
			uri: Uri,
			selection: String?,
			selectionArgs: Array<String>?,
		): Int {
			val place = stored.size
			stored += "delete WHERE $selection"
			pause(ContentArrayReader.current(), place)
			return 1
		}

		override fun onCreate() = true

		override fun getType(uri: Uri): String? = null

		override fun query(
			uri: Uri,
			projection: Array<String>?,
			selection: String?,
			selectionArgs: Array<String>?,
			sortOrder: String?,
		): Cursor? = null

		override fun bulkInsert(
			uri: Uri,
			values: Array<ContentValues?>,
		) = ContentArrays.insertAll(this, uri, values)

		override fun applyBatch(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> =
			ContentArrays.applyAll(this, operations)
	}

	/** One with a loop of its own, or that leaves it to Android after all. */
	private inner class OwnLoop(
		private val delegates: Boolean = false,
	) : Provider() {
		override fun bulkInsert(
			uri: Uri,
			values: Array<ContentValues?>,
		): Int {
			val given = ContentArrays.inserting(values)
			try {
				if (delegates) return ContentArrays.insertAll(this, uri, given)
				for (i in given.indices) {
					ContentArrays.loaded(given[i])
					ContentArrays.loaded("another array's")
					insert(uri, given[i])
				}
				return given.size
			} finally {
				ContentArrays.leave()
			}
		}
	}

	private fun values(vararg values: Pair<String, Any?>) =
		ContentValues().apply {
			for ((key, value) in values) if (value is Int) put(key, value) else ContentArrays.put(this, key, value)
		}

	private fun rowsOf(array: StatementArray?) = array!!.rows.map { listOf<Any?>(it.index) + it.values }

	/** Does what a breakpoint and the user's edit do, at a statement that has not run. */
	private fun StatementArray.edit(change: (List<StatementArray.Row>) -> List<StatementArray.Row>) {
		val rows = change(remaining(ran = false))
		assertThat(editable).isTrue()
		assertThat(refusal(false, rows)).isNull()
		withRemaining(false, rows).apply(ran = false)
	}

	private fun StatementArray.Row.with(
		column: Int,
		value: Any?,
	) = StatementArray.Row(index, List(maxOf(values.size, column + 1)) { if (it == column) value else values.getOrNull(it) }, item)

	private fun added(vararg values: Any?) = StatementArray.Row(0, values.toList())

	@Before
	fun arm() {
		RoomArrays.armed = true
	}

	@After
	fun disarm() {
		RoomArrays.armed = false
		assertWithMessage("nothing is left behind").that(ContentArrays.current()).isNull()
	}

	@Test
	fun theItemsOfBulkInsertAreShownByKey() {
		val items = arrayOf<ContentValues?>(values("name" to "a"), null, values("id" to 2, "name" to null), values("data" to bytes))
		for (provider in listOf(Provider(), OwnLoop(), OwnLoop(delegates = true))) {
			stored.clear()
			val seen = mutableListOf<Int?>()
			pause = { array, _ ->
				seen += array!!.index
				assertThat(array.size).isEqualTo(4)
				assertThat(array.origin.source).isEqualTo("bulkInsert")
				val columns = array.origin.columns!!
				assertThat(columns).containsExactly("name", "id", "data")
				val shown = array.rows.associate { row -> row.index to columns.zip(row.values).toMap().filterValues { it != null } }
				assertThat(shown.keys).containsExactly(0, 2, 3).inOrder()
				assertThat(shown[0]).isEqualTo(mapOf("name" to "a"))
				assertThat(shown[2]).isEqualTo(mapOf("id" to 2L))
				assertThat(shown[3]!!["data"] as ByteArray).isEqualTo(bytes)
			}
			assertThat(provider.bulkInsert(uri, items)).isEqualTo(4)
			// A null item cannot be told from others that are taken out
			assertThat(seen.filterIndexed { i, _ -> i != 1 || provider::class != OwnLoop::class }).containsAtLeast(0, 2, 3).inOrder()
			assertThat(stored).containsExactly("insert name=a", "insert null", "insert id=2,name=null", "insert data=[1]").inOrder()
		}
	}

	@Test
	fun androidsOwnLoopStoresItemsAddedRemovedChangedAndReordered() {
		val items = arrayOf<ContentValues?>(values("id" to 0), values("id" to 1, "on" to 1), values("id" to 2), null, values("id" to 3))
		for (provider in listOf(Provider(), OwnLoop(delegates = true))) {
			stored.clear()
			pause = { array, place ->
				if (place == 0) {
					// 3 moved up, 1 changed, 2 removed, one added
					array!!.edit { (one, _, three) -> listOf(three, one.with(0, "x"), added(9L, null)) }
				}
				if (place == 1) {
					assertThat(array!!.edited).isTrue()
					assertThat(array.index).isEqualTo(1)
					assertThat(array.size).isEqualTo(5)
				}
			}
			// 0, 1, 3 and the null one
			assertThat(provider.bulkInsert(uri, items)).isEqualTo(4)
			assertThat(stored).containsExactly("insert id=0", "insert id=3", "insert id=x,on=1", "insert id=9", "insert null").inOrder()
			assertWithMessage("the caller's").that(items[1]!!.get("id")).isEqualTo(1)
		}
	}

	@Test
	fun anEditCanBeEditedAtALaterItem() {
		pause = { array, place ->
			if (place == 0) array!!.edit { (one) -> listOf(one, added(7L), added(8L)) }
			if (place == 2) array!!.edit { (eight) -> listOf(eight.with(0, 80L), added(null)) }
		}
		assertThat(Provider().bulkInsert(uri, arrayOf<ContentValues?>(values("id" to 0), values("id" to 1)))).isEqualTo(2)
		assertThat(stored).containsExactly("insert id=0", "insert id=1", "insert id=7", "insert id=80", "insert ").inOrder()
	}

	@Test
	fun aProvidersOwnLoopStoresItemsChangedAndReordered() {
		val items = arrayOf<ContentValues?>(values("id" to 0), values("id" to 1, "on" to 1), values("id" to 2))
		pause = { array, place ->
			if (place == 0) {
				assertThat(array!!.refusal(false, array.remaining(false).take(1))).contains("not added or removed")
				array.edit { (one, two) -> listOf(two, one.with(0, null)) }
			}
			// The first edit has moved it
			if (place == 1) array!!.edit { (one) -> listOf(one.with(1, 5L)) }
		}
		assertThat(OwnLoop().bulkInsert(uri, items)).isEqualTo(3)
		assertThat(stored).containsExactly("insert id=0", "insert id=2", "insert id=null,on=5").inOrder()
		assertWithMessage("the caller's").that(items[1]!!.get("id")).isEqualTo(1)
	}

	@Test
	fun aProviderWhoseLoopIsElsewhereHasAnArrayWithoutAPlace() {
		ContentArrays.inserting(arrayOf<ContentValues?>(values("id" to 0)))
		val array = ContentArrayReader.current()!!
		assertThat(array.index).isNull()
		assertThat(array.editable).isFalse()
		assertThat(rowsOf(array)).containsExactly(listOf<Any?>(0, 0L))
		ContentArrays.leave()
	}

	private fun operations() =
		arrayListOf(
			ContentProviderOperation.newInsert(uri).withValue("name", "a").build(),
			ContentProviderOperation
				.newInsert(uri)
				.withValue("name", "b")
				.withValueBackReference("parent", 0)
				.build(),
			ContentProviderOperation
				.newUpdate(uri)
				.withValue("name", "c")
				.withSelection("id = ?", arrayOf("5"))
				.withExpectedCount(1)
				.build(),
			ContentProviderOperation.newDelete(uri).withSelection("id = 6", null).build(),
		)

	@Test
	fun theOperationsOfApplyBatchAreShownWithTheirValues() {
		val seen = mutableListOf<Int?>()
		pause = { array, _ ->
			seen += array!!.index
			assertThat(array.origin.source).isEqualTo("applyBatch")
			assertThat(array.origin.columns).containsExactly("operation", "uri", "name", "parent").inOrder()
			assertThat(rowsOf(array))
				.containsExactly(
					listOf(0, "insert", "$uri", "a"),
					listOf(1, "insert", "$uri", "b", "<result of 0>"),
					listOf(2, "update", "$uri", "c"),
					listOf(3, "delete", "$uri"),
				).inOrder()
		}
		val results = Provider().applyBatch(operations())
		assertThat(seen).containsExactly(0, 1, 2, 3).inOrder()
		assertThat(results.map { it.uri?.lastPathSegment ?: it.count }).containsExactly("100", "101", 1, 1).inOrder()
		assertThat(stored)
			.containsExactly("insert name=a", "insert name=b,parent=100", "update name=c WHERE id = ? [5]", "delete WHERE id = 6")
			.inOrder()
	}

	@Test
	fun theValuesOfApplyBatchCanBeChangedAndNothingElse() {
		pause = { array, place ->
			if (place == 0) {
				val rows = array!!.remaining(false)
				assertThat(rows).hasSize(3)
				assertThat(array.refusal(false, rows.reversed())).contains("reordered")
				assertThat(array.refusal(false, rows + added())).contains("added")
				assertThat(array.refusal(false, rows.map { it.with(0, "update") })).contains("The operation")
				assertThat(array.refusal(false, rows.map { it.with(2, "x") })).contains("WHERE operation IN")
				array.edit { (one, two, three) -> listOf(one.with(2, null), two.with(2, "x"), three) }
			}
			if (place == 1) {
				assertThat(array!!.edited).isTrue()
				assertThat(array.remaining(false).first().values).isEqualTo(listOf("update", "$uri", "x"))
				array.edit { (two, three) -> listOf(two.with(3, 1.5), three) }
			}
		}
		Provider().applyBatch(operations())
		assertThat(stored)
			.containsExactly(
				"insert name=a",
				"insert name=null,parent=100",
				"update name=x,parent=1.5 WHERE id = ? [5]",
				"delete WHERE id = 6",
			).inOrder()
	}

	@Test
	fun aCallInsideAnotherHasItsOwnArrayAndWithoutBreakpointsThereIsNone() {
		pause = { array, place ->
			assertThat(array!!.size).isEqualTo(if (place in 1..2) 2 else 1)
			if (place == 0) Provider().bulkInsert(uri, arrayOf<ContentValues?>(values("id" to 1), values("id" to 2)))
			if (place == 0) assertThat(ContentArrayReader.current()!!.size).isEqualTo(1)
		}
		Provider().applyBatch(operations().apply { subList(1, size).clear() })
		assertThat(stored).hasSize(3)

		RoomArrays.armed = false
		pause = { array, _ -> assertThat(array).isNull() }
		for (provider in listOf(Provider(), OwnLoop(), OwnLoop(delegates = true))) {
			stored.clear()
			assertThat(provider.bulkInsert(uri, arrayOf<ContentValues?>(values("id" to 1), null))).isEqualTo(2)
			assertThat(provider.applyBatch(operations())).hasLength(4)
			assertThat(stored).hasSize(6)
		}
		assertThat(ContentArrayReader.current()).isNull()
	}
}
