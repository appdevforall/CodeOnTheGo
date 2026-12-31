package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assert.assertThrows
import org.junit.Test

class StatementArrayTest {
	private fun statement(
		count: Int,
		vararg columns: String?,
	) = PausedStatement(
		1,
		1,
		null,
		"/data/a.db",
		"sql",
		List(count) { null },
		"main",
		false,
		0,
		argColumns = columns.map { name -> name?.let { ParameterColumn("t", it) } },
	)

	@Test
	fun theColumnsHaveNamesThatDiffer() {
		assertThat(StatementArrayQuery.columnsOf(statement(3, "id", "name", "ID"))).containsExactly("id", "name", "ID_2").inOrder()
		assertThat(StatementArrayQuery.columnsOf(statement(4, "a", null, "Array_Index")))
			.containsExactly("a", "arg_1", "Array_Index_2", "arg_3")
			.inOrder()
		assertThat(StatementArrayQuery.columnsOf(statement(3, "a", "a_2", "A"))).containsExactly("a", "a_2", "A_3").inOrder()
	}

	@Test
	fun theRowsGoIntoATableOfItsOwnInMemory() {
		val filled = mutableListOf<Pair<String, List<Any?>>>()
		val answer = QueryResult(listOf("n"), listOf(listOf(1L)), 0, false)
		val engine =
			FakeDebugEngine({ path, _, sql, _ ->
				assertThat(path).isEqualTo(":memory:")
				assertThat(sql).isEqualTo("SELECT 1")
				answer
			}, { _, sql, args ->
				filled += sql to args
				ExecuteResult(0, null)
			})
		// A row can be short: the app's bind function left out its last values
		val rows = List(1001) { StatementArray.Row(it, if (it == 0) listOf("only") else listOf("a", it.toLong())) }
		val limits = QueryLimits(10, 10, 10, 10)
		val query = StatementArrayQuery(engine)
		assertThat(query.query(StatementArray(1001, 0, rows), listOf("a\"b", "c"), "SELECT 1", 0, limits, 5)).isEqualTo(answer)

		assertThat(engine.openedServerConnections).containsExactly(":memory:" to true)
		assertThat(engine.closedServerConnections).isEqualTo(1)
		assertThat(filled[0].first).isEqualTo("CREATE TABLE array(array_index INTEGER PRIMARY KEY, \"a\"\"b\", \"c\")")
		assertThat(filled).hasSize(3)
		for ((sql, args) in filled.drop(1)) assertThat(sql.count { it == '?' }).isEqualTo(args.size)
		assertThat(filled[1].first).startsWith("INSERT INTO array VALUES(?,?,?),(?,?,?)")
		assertThat(filled[1].second.take(6)).containsExactly(0L, "only", null, 1L, "a", 1L).inOrder()
		assertThat(filled[2].second.takeLast(3)).containsExactly(1000L, "a", 1000L).inOrder()
		assertThat(filled[1].second.size + filled[2].second.size).isEqualTo(1001 * 3)

		assertThrows(IllegalArgumentException::class.java) {
			query.query(StatementArray(1, 0, rows), List(2000) { "c$it" }, "SELECT 1", 0, limits, 5)
		}
	}

	@Test
	fun anEmptyArrayStillHasItsTable() {
		val filled = mutableListOf<String>()
		val engine =
			FakeDebugEngine(executeAnswer = { _, sql, _ ->
				filled += sql
				ExecuteResult(0, null)
			})
		StatementArrayQuery(engine).query(StatementArray(2, null, emptyList()), listOf("a"), "SELECT 1", 0, QueryLimits(1, 1, 1, 1), 5)
		assertThat(filled).hasSize(1)
	}

	@Test
	fun anEditReadsTheRowsBackWithTheItemsTheyWere() {
		val ran = mutableListOf<Pair<String, List<Any?>>>()
		var asked = ""
		var answer = QueryResult(listOf("i", "a"), listOf(listOf(2L, "y"), listOf(0L, "new"), listOf(1L, "x")), 0, false)
		val engine =
			FakeDebugEngine({ path, _, sql, _ ->
				assertThat(path).isEqualTo(":memory:")
				asked = sql
				answer
			}, { _, sql, args ->
				ran += sql to args
				ExecuteResult(if (sql == "EDIT") 4 else 0, null)
			})
		val rows = listOf(StatementArray.Row(5, listOf("x"), 6), StatementArray.Row(6, listOf("y"), 0))
		val editor = StatementArrayEditor(engine)
		val result = editor.edit(rows, listOf("RowId"), "EDIT", 5)
		assertThat(result.changes).isEqualTo(4)
		assertThat(result.rows.map { it.values.single() to it.item }).containsExactly("y" to 0, "new" to 0, "x" to 6).inOrder()
		assertThat(ran.map { it.first })
			.containsExactly(
				"CREATE TABLE array(array_index, \"RowId\")",
				"INSERT INTO array VALUES(?,?),(?,?)",
				"CREATE TABLE deleted_rows(id)",
				"CREATE TRIGGER on_delete AFTER DELETE ON array BEGIN INSERT INTO deleted_rows VALUES(old._rowid_); END",
				"EDIT",
			).inOrder()
		assertThat(ran[1].second).containsExactly(5L, "x", 6L, "y").inOrder()
		assertWithMessage("as ParseTreeTest runs it").that(asked).isEqualTo(
			"SELECT CASE WHEN _rowid_ BETWEEN 1 AND 2 AND _rowid_ NOT IN (SELECT id FROM deleted_rows) THEN _rowid_ ELSE 0 END, " +
				"\"RowId\" FROM array ORDER BY array_index IS NULL, array_index, _rowid_",
		)
		assertThat(engine.closedServerConnections).isEqualTo(1)

		for (large in listOf(answer.copy(rows = List(StatementArray.MAX_ROWS + 1) { listOf(0L, null) }), answer.copy(truncatedCells = 1))) {
			answer = large
			assertThrows(StatementArrayEditor.TooLargeException::class.java) { editor.edit(rows, listOf("a"), "EDIT", 5) }
		}
	}

	@Test
	fun theSameValueIsWhatSqliteStoresTheSame() {
		assertThat(StatementArray.same(1L, true)).isTrue()
		assertThat(StatementArray.same(byteArrayOf(1), byteArrayOf(1))).isTrue()
		assertThat(StatementArray.same(1L, 1.0)).isFalse()
		assertThat(StatementArray.same(null, 0L)).isFalse()
	}
}
