package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test

/** With adapters that call [RoomArrays] as Room's do once the Gradle plugin has rewritten them (its RoomArrayRewriterTest). */
class RoomArrayReaderTest {
	/** Of both of Room's: with a `Float`, a `boolean` and so on, and functions that are not for binding. */
	interface Statement {
		fun bindLong(
			index: Int,
			value: Long,
		)

		fun bindInt(
			index: Int,
			value: Int,
		)

		fun bindDouble(
			index: Int,
			value: Double,
		)

		fun bindFloat(
			index: Int,
			value: Float,
		)

		fun bindBoolean(
			index: Int,
			value: Boolean,
		)

		fun bindText(
			index: Int,
			value: String,
		)

		fun bindBlob(
			index: Int,
			value: ByteArray,
		)

		fun bindNull(index: Int)

		fun getLong(index: Int): Long

		fun step(): Boolean

		fun reset()
	}

	abstract class Adapter<T> {
		protected abstract fun createQuery(): String

		protected abstract fun bind(
			statement: Statement,
			item: T,
		)

		/** Runs [stored] where Room would run the statement. */
		fun store(
			items: Any,
			stored: (T) -> Unit,
		) {
			RoomArrays.clear(this)
			@Suppress("UNCHECKED_CAST")
			for (item in (if (items is Array<*>) items.asList() else items as Iterable<*>) as Iterable<T?>) {
				if (item == null) continue
				RoomArrays.binding(item, this, items)
				stored(item)
			}
			RoomArrays.clear(this)
		}
	}

	class User(
		val id: Long,
		val name: String?,
	)

	private open class UserAdapter : Adapter<User>() {
		override fun createQuery() = " INSERT INTO user VALUES(?, ?)"

		override fun bind(
			statement: Statement,
			item: User,
		) {
			statement.bindLong(1, item.id)
			if (item.name == null) statement.bindNull(2) else statement.bindText(2, item.name)
			assertThat(statement.step()).isFalse()
			assertThat(statement.getLong(1)).isEqualTo(0)
			statement.reset()
		}
	}

	private val sql = "INSERT INTO user VALUES(?, ?)"

	private fun current() = RoomArrayReader.current(sql)

	private fun rowsOf(array: StatementArray?) = array!!.rows.map { listOf<Any?>(it.index) + it.values }

	@After
	fun clear() {
		RoomArrays.state().plan = null
		RoomArrays.clear(null)
		RoomArrays.clearUpsert()
	}

	@Test
	fun everyItemIsReadWithItsPlace() {
		val twice = User(3, "c")
		val items = listOf(User(1, "a"), null, User(2, null), twice, twice)
		for (source in listOf(items, items.toTypedArray(), LinkedHashSet(items))) {
			val seen = mutableListOf<Int?>()
			UserAdapter().store(source) {
				val array = current()!!
				seen += array.index
				assertThat(array.size).isEqualTo(if (source is Set<*>) 4 else 5)
				assertThat(rowsOf(array).take(3))
					.containsExactly(listOf(0, 1L, "a"), listOf<Any?>(2, 2L, null), listOf(3, 3L, "c"))
					.inOrder()
			}
			assertThat(seen).isEqualTo(if (source is Set<*>) listOf(0, 2, 3) else listOf(0, 2, 3, 4))
			assertThat(current()).isNull()
		}
	}

	@Test
	fun thereIsNoArrayForAnotherStatementASingleItemOrOnePass() {
		UserAdapter().store(listOf(User(1, "a"))) {
			assertThat(RoomArrayReader.current("SELECT last_insert_rowid()")).isNull()
			assertThat(current()).isNotNull()
		}
		var passes = 0
		val once =
			Iterable {
				passes++
				listOf(User(1, "a")).iterator()
			}
		UserAdapter().store(once) { assertThat(current()).isNull() }
		assertThat(passes).isEqualTo(1)
		RoomArrays.clear(null)
		RoomArrays.binding(User(1, "a"), UserAdapter(), null)
		assertThat(current()).isNull()
	}

	@Test
	fun anUpsertsInsertAndUpdateBothHaveTheArray() {
		val items = listOf(User(1, "a"), User(1, "a"), User(2, "b"))
		val seen = mutableListOf<Int?>()
		for (item in items) {
			RoomArrays.upserting(item, items)
			repeat(2) {
				RoomArrays.clear(null)
				RoomArrays.binding(item, UserAdapter(), null)
				seen += current()!!.index
				RoomArrays.clear(null)
			}
		}
		assertThat(seen).containsExactly(0, 0, 1, 1, 2, 2).inOrder()
		RoomArrays.clear(null)
		RoomArrays.binding(User(9, "z"), UserAdapter(), null)
		assertThat(current()).isNull()
	}

	@Test
	fun anUpsertsNullItemsAreNotCounted() {
		val twice = User(1, "a")
		val items = listOf(null, twice, twice)
		val seen = mutableListOf<Int?>()
		for (item in items) {
			RoomArrays.upserting(item, items)
			RoomArrays.clear(null)
			// As Room's insert adapter
			if (item == null) continue
			RoomArrays.binding(item, UserAdapter(), null)
			seen += current()!!.index
		}
		assertThat(seen).containsExactly(1, 2).inOrder()
	}

	@Test
	fun theValuesAreAsSqliteStoresThem() {
		val adapter =
			object : Adapter<Any>() {
				override fun createQuery() = sql

				override fun bind(
					statement: Statement,
					item: Any,
				) {
					// The last first, and one left out
					statement.bindBlob(8, byteArrayOf(1))
					statement.bindInt(1, 5)
					statement.bindDouble(2, 0.5)
					statement.bindFloat(3, 1.5f)
					statement.bindBoolean(4, true)
					statement.bindBoolean(5, false)
					statement.bindText(6, "t")
				}
			}
		adapter.store(listOf("x")) {
			val values = current()!!.rows.single().values
			assertThat(values.dropLast(1)).containsExactly(5L, 0.5, 1.5, 1L, 0L, "t", null).inOrder()
			assertThat(values.last() as ByteArray).isEqualTo(byteArrayOf(1))
		}
	}

	@Test
	fun anItemThatCannotBeReadIsLeftOut() {
		val adapter =
			object : UserAdapter() {
				override fun bind(
					statement: Statement,
					item: User,
				) {
					super.bind(statement, item)
					check(item.id != 2L)
				}
			}
		adapter.store(listOf(User(1, "a"), User(2, "b"), User(3, "c"))) {
			assertThat(current()!!.size).isEqualTo(3)
			assertThat(current()!!.rows.map { it.index }).containsExactly(0, 2).inOrder()
		}
	}

	@Test
	fun theCountIsNotTrustedIfAConverterUsedRoomToo() {
		val items = listOf(User(1, "a"), User(2, "b"))
		RoomArrays.binding(items[0], UserAdapter(), items)
		RoomArrays.clear(null)
		RoomArrays.binding(items[1], UserAdapter(), items)
		assertThat(current()!!.index).isEqualTo(1)
	}

	@Test
	fun aLongArrayIsReadInPart() {
		val many = List(StatementArray.MAX_ROWS + 5) { User(it.toLong(), null) }
		RoomArrays.binding(many[0], UserAdapter(), many)
		assertThat(current()!!.size).isEqualTo(many.size)
		assertThat(current()!!.rows).hasSize(StatementArray.MAX_ROWS)

		RoomArrays.clear(null)
		val large = "x".repeat((StatementArray.MAX_BYTES / 4).toInt() - 100)
		val few = List(5) { User(it.toLong(), large) }
		RoomArrays.binding(few[4], UserAdapter(), few)
		assertThat(current()!!.rows).hasSize(2)
		assertThat(current()!!.index).isEqualTo(4)
	}

	/** As the plan's store does around the statement of an item whose array can be edited. */
	private fun running(
		statement: Any,
		block: () -> Unit,
	) {
		RoomArrays.state().running = statement
		block()
		RoomArrays.state().running = null
	}

	private fun plan() =
		RoomArrays
			.state()
			.plan.rows
			.map { it.values to it.item }

	private fun row(
		item: Int,
		vararg values: Any?,
	) = StatementArray.Row(0, values.toList(), item)

	@Test
	fun anArrayIsEditedAtAnItemAndAgainLater() {
		val items = listOf(User(1, "a"), null, User(2, "b"), User(3, "c"))
		val adapter = UserAdapter()
		RoomArrays.binding(items[0], adapter, items)
		assertThat(current()!!.editable).isFalse()
		RoomArrays.binding(items[2], adapter, items)
		running("statement") {
			val array = current()!!
			assertThat(array.editable).isTrue()
			assertThat(array.remaining(ran = false).map { it.item }).containsExactly(2, 3).inOrder()
			assertThat(array.remaining(ran = true).map { it.item }).containsExactly(3)
			val edited = array.withRemaining(ran = false, listOf(row(3, 3L, "C"), row(0, 9L, "x"), row(2, 2L, "b")))
			assertThat(RoomArrays.state().plan).isNull()
			edited.apply(ran = false)
			val plan = RoomArrays.state().plan
			assertThat(plan()).containsExactly(listOf(3L, "C") to 3, listOf(9L, "x") to 0, listOf(2L, "b") to 2).inOrder()

			// The app's second statement of it, for the row the user added
			plan.position = 1
			val second = current()!!
			assertThat(second.index).isEqualTo(3)
			assertThat(second.size).isEqualTo(5)
			assertThat(second.edited).isTrue()
			assertThat(rowsOf(second))
				.containsExactly(listOf(0, 1L, "a"), listOf(2, 3L, "C"), listOf(3, 9L, "x"), listOf(4, 2L, "b"))
				.inOrder()
			assertThat(RoomArrayReader.current("SELECT changes()")).isNull()
			second.withRemaining(ran = true, emptyList()).also { assertThat(it.skips).isFalse() }.apply(ran = true)
			assertThat(plan().map { it.second }).containsExactly(3, 0).inOrder()
			assertThat(current()!!.size).isEqualTo(4)
			second.withRemaining(ran = false, emptyList()).also { assertThat(it.skips).isTrue() }.apply(ran = false)
			assertThat(plan().map { it.second }).containsExactly(3)
		}
	}

	@Test
	fun anEditAfterTheItemRanLeavesItsRow() {
		val items = listOf(User(1, "a"), User(2, "b"))
		RoomArrays.binding(items[0], UserAdapter(), items)
		running("statement") {
			current()!!.withRemaining(ran = true, listOf(row(0, 7L, "n"), row(2, 2L, "b"))).apply(ran = true)
			assertThat(plan().map { it.second }).containsExactly(1, 0, 2).inOrder()
			assertThat(rowsOf(current())).containsExactly(listOf(0, 1L, "a"), listOf(1, 7L, "n"), listOf(2, 2L, "b")).inOrder()
		}
	}

	@Test
	fun whatCannotBeEditedSaysSo() {
		val many = List(StatementArray.MAX_ROWS + 5) { User(it.toLong(), null) }
		val adapter = UserAdapter()
		running("statement") {
			RoomArrays.binding(many[0], adapter, many)
			val array = current()!!
			assertThat(array.editable).isTrue()
			// Those past the limit follow, as the app has them
			assertThat(array.withRemaining(ran = false, listOf(row(1, 0L, null))).size).isEqualTo(6)
			many.drop(1).forEach { RoomArrays.binding(it, adapter, many) }
			assertThat(current()!!.index).isEqualTo(many.lastIndex)
			assertThat(current()!!.editable).isFalse()

			RoomArrays.clear(adapter)
			val two = listOf(User(1, "a"), User(2, "b"))
			// A type converter used Room too, so the count is wrong.
			RoomArrays.binding(two[1], adapter, two)
			assertThat(current()!!.index).isEqualTo(1)
			assertThat(current()!!.editable).isFalse()
		}
	}

	@Test
	fun aPlanStaysWhileAnotherAdapterIsUsed() {
		val adapter = UserAdapter()
		RoomArrays.state().plan = RoomArrayPlan(adapter, "statement", 1, 0, emptySet())
		RoomArrays.clear(UserAdapter())
		assertThat(RoomArrays.state().plan).isNotNull()
		val items = listOf(User(1, "a"))
		RoomArrays.binding(items[0], UserAdapter(), items)
		running("another") { assertThat(current()!!.editable).isFalse() }
		RoomArrays.clear(adapter)
		assertThat(RoomArrays.state().plan).isNull()
	}
}
