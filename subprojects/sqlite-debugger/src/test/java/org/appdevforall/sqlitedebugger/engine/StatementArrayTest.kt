package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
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
}
