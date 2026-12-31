package org.appdevforall.sqlitedebugger.engine

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues

/** Reads the array that [ContentArrays] knows of. */
internal object ContentArrayReader {
	/** The array that a content provider is storing on this thread, or null. Any statement it runs meanwhile counts as part of it. */
	fun current(): StatementArray? {
		val call = ContentArrays.current() ?: return null
		return when {
			call.items != null -> values(call)
			call.operations != null -> operations(call)
			else -> null
		}
	}

	private fun values(call: ContentArrays.Call): StatementArray {
		val table = Table(emptyList())
		call.items.forEachIndexed { i, item -> item.values?.let { table.add(i, emptyList(), it, item.number) } }
		val rules = if (call.ownLoop) StatementArray.Rules.ANY else StatementArray.Rules.SAME_COUNT
		return table.array(call, call.items.size, "bulkInsert", rules) { array, places -> store(call, table.keys, array, places) }
	}

	/** Has the app store the rows of [array] not stored yet in place of the items at [places]. */
	private fun store(
		call: ContentArrays.Call,
		keys: List<String>,
		array: StatementArray,
		places: Set<Int>,
	) {
		val items = call.items
		val own = places.map { items[it] }.filter { it.number != 0 }.associateBy { it.number }
		val new =
			array.remaining(ran = true).map { row ->
				val values = own[row.item]?.let { ContentValues(it.values) } ?: ContentValues()
				keys.forEachIndexed { i, key ->
					val value = row.values.getOrNull(i)
					// Leaves out what an added row has no value for, and what was missing in the app's: the column's default applies.
					if (!StatementArray.same(value, values.get(key))) ContentArrays.put(values, key, value)
				}
				ContentArrays.Item(values, row.item)
			}
		if (call.ownLoop) {
			val next = call.index + 1
			// Those that could not be read stay, after the others.
			val unread = (next until items.size).filter { it !in places }.map { items[it] }
			items.subList(next, items.size).clear()
			items += new
			items += unread
		} else {
			// The provider reads its array itself, and may have it in a list by now.
			places.sorted().zip(new).forEach { (place, item) ->
				val values = items[place].values
				values.clear()
				values.putAll(item.values)
				items[place] = ContentArrays.Item(values, item.number)
			}
		}
		call.edited = true
	}

	private fun operations(call: ContentArrays.Call): StatementArray {
		val operations = call.operations
		val table = Table(OPERATION_COLUMNS)
		val results = List(2) { n -> Array(operations.size) { ContentProviderResult(it + n * operations.size) } }
		operations.forEachIndexed { i, operation ->
			if (operation !is ContentProviderOperation) return@forEachIndexed
			// One can take a value from the result of an operation that is not there: it will fail, and is left out.
			val values = runCatching { valuesOf(operation, results) }.getOrNull() ?: return@forEachIndexed
			call.edits[i]?.forEach { (key, value) -> ContentArrays.put(values, key, value) }
			table.add(i, listOf(typeOf(operation), operation.uri.toString()), values, i + 1)
		}
		val shown = table.rows.associateBy { it.index }
		return table.array(call, operations.size, "applyBatch", StatementArray.Rules.VALUES) { array, _ ->
			for (row in array.remaining(ran = true)) {
				val before = shown.getValue(row.item - 1).values
				table.keys.forEachIndexed { k, key ->
					val i = OPERATION_COLUMNS.size + k
					val value = row.values.getOrNull(i)
					if (!StatementArray.same(value, before.getOrNull(i))) call.edits.getOrPut(row.item - 1, ::HashMap)[key] = value
				}
			}
			call.edited = true
		}
	}

	/** A value that will be an earlier operation's result says which one: it differs between the two made-up [results]. */
	private fun valuesOf(
		operation: ContentProviderOperation,
		results: List<Array<ContentProviderResult>>,
	): ContentValues {
		val (first, second) = results.map { operation.resolveValueBackReferences(it, it.size) }
		val values = first?.let(::ContentValues) ?: return ContentValues()
		for (key in first.keySet()) {
			if (first.get(key) != second!!.get(key)) values.put(key, "<result of ${first.get(key)}>")
		}
		return values
	}

	private fun typeOf(operation: ContentProviderOperation) =
		when {
			operation.isInsert -> "insert"
			operation.isUpdate -> "update"
			operation.isDelete -> "delete"
			operation.isAssertQuery -> "assert"
			else -> "call"
		}

	/** Collects rows whose columns are [first] and then every key that an item has. */
	private class Table(
		private val first: List<String>,
	) {
		private val places = LinkedHashMap<String, Int>()
		private var budget = StatementArray.MAX_BYTES
		val rows = ArrayList<StatementArray.Row>()
		val keys get() = places.keys.toList()

		fun add(
			index: Int,
			own: List<String>,
			values: ContentValues,
			number: Int,
		) {
			if (rows.size == StatementArray.MAX_ROWS || budget <= 0) return
			val row = ArrayList<Any?>(own)
			for ((key, value) in values.valueSet()) {
				val at = first.size + places.getOrPut(key) { places.size }
				while (row.size <= at) row += null
				row[at] = StatementArray.valueOf(value)
			}
			budget -= row.sumOf(StatementArray::bytesOf)
			if (budget >= 0) rows += StatementArray.Row(index, row, number)
		}

		fun array(
			call: ContentArrays.Call,
			size: Int,
			source: String,
			rules: StatementArray.Rules,
			store: (array: StatementArray, places: Set<Int>) -> Unit,
		): StatementArray {
			val index = call.index.takeIf { it in 0 until size }
			val next = rows.mapTo(HashSet()) { it.index }.apply { removeAll { it <= call.index } }
			return StatementArray(
				size = size,
				index = index,
				rows = rows,
				unread = size - 1 - (index ?: -1) - next.size,
				store = if (index == null) null else { array, _ -> store(array, next) },
				edited = call.edited,
				origin = StatementArray.Origin(source, StatementArrayQuery.distinct(first + keys), rules),
			)
		}
	}

	private val OPERATION_COLUMNS = listOf("operation", "uri")
}
