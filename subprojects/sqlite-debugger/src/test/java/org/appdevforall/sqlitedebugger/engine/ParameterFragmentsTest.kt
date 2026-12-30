package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ParameterFragmentsTest {
	private fun pieces(sql: String): List<String> =
		ParameterFragments
			.of(sql, (1..50).toSet())
			.toSortedMap()
			.values
			.toList()

	@Test
	fun aParameterIsShownWithTheExpressionItIsPartOf() {
		val cases =
			listOf(
				"SELECT * FROM foo WHERE a = 1 AND lower(bar) = ? ORDER BY bar" to listOf("lower(bar) = ?"),
				"SELECT * FROM foo LIMIT ? OFFSET ?" to listOf("LIMIT ?", "OFFSET ?"),
				"SELECT * FROM foo LIMIT ? + 1;" to listOf("LIMIT ? + 1"),
				"SELECT * FROM foo LIMIT ?, ?" to listOf("LIMIT ?", "LIMIT ?, ?2"),
				"SELECT * FROM foo ORDER BY ? DESC" to listOf("BY ? DESC"),
				"SELECT * FROM foo WHERE bar = lower(trim(?)) OR x" to listOf("bar = lower(trim(?))"),
				"SELECT * FROM foo WHERE bar LIKE '%' || ? || '%'" to listOf("bar LIKE '%' || ? || '%'"),
				"SELECT * FROM foo WHERE baz BETWEEN ? + 1 AND ? AND x = 1" to
					listOf("baz BETWEEN ?1 + 1 AND ?", "baz BETWEEN ? + 1 AND ?2"),
				"SELECT * FROM foo WHERE abs(x) IN (?, 2, ?) AND y" to listOf("abs(x) IN (?1, 2, ?)", "abs(x) IN (?, 2, ?2)"),
				"SELECT * FROM foo WHERE (? IS NULL OR x)" to listOf("? IS NULL"),
				"SELECT a, ?, b FROM foo" to listOf("SELECT a, ?"),
				"SELECT a, ? AS n FROM foo" to listOf("? AS n"),
				"SELECT * FROM foo WHERE f(x) = (SELECT max(y) + ? FROM bar)" to listOf("max(y) + ?"),
				"SELECT CASE WHEN f(x) = ? THEN ? ELSE 1 END" to listOf("f(x) = ?", "THEN ?"),
				"SELECT * FROM foo WHERE CASE x WHEN 1 THEN 2 END + 1 = ?" to listOf("CASE x WHEN 1 THEN 2 END + 1 = ?"),
				"INSERT INTO foo VALUES(1, lower(?), ? + 1)" to listOf("lower(?)", "? + 1"),
				"INSERT INTO foo(a, b) VALUES (1, 2), (?, ?)" to listOf("(?1, ?)", "(?, ?2)"),
				"INSERT INTO foo VALUES (?, 1)" to listOf("VALUES (?, 1)"),
				"UPDATE foo SET n = n + ?, m = 1" to listOf("n = n + ?"),
			)
		assertThat(cases.map { (sql, _) -> sql to pieces(sql) }).isEqualTo(cases)
	}

	@Test
	fun parametersAreNumberedAsSqliteDoes() {
		val sql = "SELECT f(:a) , g(?), h(@b), f2(:a), i(?7), j(?), k(\$c)"
		assertThat(ParameterFragments.of(sql, (1..20).toSet()))
			.containsExactly(1, "f(:a)", 2, "g(?)", 3, "h(@b)", 7, "i(?7)", 8, "j(?)", 9, "k(\$c)")
	}

	@Test
	fun aNameCanGoOnAsInTcl() {
		assertThat(ParameterFragments.of("SELECT f(\$x::y), g(:a(1)), h(@b::c::d), i(?), j(:a", (1..20).toSet()))
			.containsExactly(1, "f(\$x::y)", 2, "g(:a(1))", 3, "h(@b::c::d)", 4, "i(?)", 5, "j(:a")
	}

	@Test
	fun aRowFarDownALongValuesIsStillARow() {
		val rows = List(300) { "(1, 2)" }.joinToString()
		assertThat(pieces("INSERT INTO t VALUES (?, 2)")).containsExactly("VALUES (?, 2)")
		assertThat(pieces("INSERT INTO t VALUES $rows, (f(?), 2)")).containsExactly("f(?)")
	}

	@Test
	fun textInStringsNamesAndCommentsIsNoParameterOrKeyword() {
		val sql = "SELECT '?''?', \"a?\", `b?`, [c?] -- ? and ?\n FROM t /* WHERE ? */ WHERE f([and]) || ' or ' /* x */ || x'00' = ?"
		assertThat(pieces(sql)).containsExactly("f([and]) || ' or ' || x'00' = ?")
	}

	@Test
	fun aLongPieceIsCutAroundTheParameter() {
		val list = List(5000) { "?" }.joinToString()
		val pieces = ParameterFragments.of("SELECT * FROM foo WHERE f(x) IN ($list)", setOf(2, 3000, 6000))
		assertThat(pieces.keys).containsExactly(2, 3000)
		assertThat(pieces.getValue(2)).startsWith("f(x) IN (?, ?2, ?, ")
		assertThat(pieces.getValue(2)).endsWith("...")
		assertThat(pieces.getValue(3000)).contains("?, ?3000, ?")
		assertThat(pieces.values.maxOf { it.length }).isLessThan(150)
		val text = "x".repeat(10_000)
		assertThat(pieces("SELECT f('$text') = ?").single().length).isLessThan(150)
	}

	@Test
	fun brokenSqlGivesSomethingAndNoError() {
		for (sql in listOf(
			"?",
			")?",
			"(?",
			"f(?",
			"CASE ?",
			"END ?",
			"a = ? )",
			"'?",
			"[?",
			"/* ?",
			"? --",
			"VALUES (?",
			"),(?",
			":",
			"?99999999999",
		)) {
			pieces(sql)
		}
		assertThat(pieces("?")).containsExactly("?")
	}
}
