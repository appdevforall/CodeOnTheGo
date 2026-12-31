package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.appdevforall.sqlitedebugger.engine.StatementExpression.Value.Column
import org.appdevforall.sqlitedebugger.engine.StatementExpression.Value.Position
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigDecimal

class StatementExpressionTest {
	private fun parse(text: String) = StatementExpression.parse(text)

	private fun refusal(text: String) = assertThrows(IllegalArgumentException::class.java) { parse(text) }.message

	private val columns = listOf(null, ParameterColumn("item", "Price"), ParameterColumn(null, "note"), ParameterColumn("other", "price"))

	private fun bind(
		text: String,
		vararg args: Any?,
		type: String? = null,
	) = parse(text).bind(args.asList(), { columns }) { c -> type.also { assertThat(c.table).isNotEqualTo("other") } }

	@Test
	fun eachValueBecomesANumberedParameter() {
		val e = parse(":price > ?2 AND @price < 9 AND name = ':x ?7' /* ?8 */ AND ?2 <> \"a?\" -- ?9")
		assertThat(e.values).containsExactly(Column("price"), Position(1)).inOrder()
		assertThat(e.columns).containsExactly("price")
		assertThat(e.sql)
			.isEqualTo("SELECT (?1 > ?2 AND ?1 < 9 AND name = ':x ?7' /* ?8 */ AND ?2 <> \"a?\" -- ?9\n) IS TRUE")
		assertThat(parse("random() % 10 = 0").values).isEmpty()
	}

	@Test
	fun whatIsNoExpressionOnValuesIsRefused() {
		assertThat(refusal("  ")).contains("blank")
		assertThat(refusal("? > 5")).contains("write ?1")
		assertThat(refusal("?0 > 5")).contains("write ?1")
		assertThat(refusal("?99999999999 > 5")).contains("write ?1")
		assertThat(refusal("1; DELETE FROM t")).contains("semicolon")
		assertThat(refusal("?1 IN (select id FROM t)")).contains("subquery")
		assertThat(refusal("?1 IN (VALUES (1))")).contains("subquery")
		parse("?1 = 'select; values'")
	}

	@Test
	fun aStatementWithoutTheValueHasNothingToEvaluate() {
		assertThat(bind("?4", 1, 2, 3)).isNull()
		assertThat(bind(":missing IS NULL", 1, 2, 3)).isNull()
		assertThat(bind("?3", 1, 2, null)).containsExactly(null)
	}

	@Test
	fun aColumnsValueIsTheFirstOneThatGoesWithIt() {
		assertThat(bind(":price", 1L, 2L, 3L, 4L)).containsExactly(2L)
	}

	@Test
	fun aValueIsBoundAsTheAppsWouldBe() {
		val bytes = byteArrayOf(1)
		assertThat(bind("?1 + ?2 + ?3 + ?4 + ?5 + ?6 + ?7", 1, 2.5f, true, "x", bytes, null, BigDecimal("1.50")))
			.containsExactly(1L, 2.5, 1L, "x", bytes, null, "1.50")
			.inOrder()
	}

	@Test
	fun aColumnsValueHasTheColumnsType() {
		fun stored(
			value: Any?,
			type: String?,
		) = bind(":price", 0, value, type = type)!!.single()
		for (type in listOf("INTEGER", "real", "DECIMAL(5,2)", "POINT")) {
			assertThat(stored("150", type)).isEqualTo(150L)
			assertThat(stored(" -1.5e1 ", type)).isEqualTo(-15.0)
			assertThat(stored("99999999999999999999", type)).isEqualTo(1e20)
			for (text in listOf("", "12a", "0x10", "NaN", "1d", "1e", ".")) assertThat(stored(text, type)).isEqualTo(text)
			assertThat(stored(7, type)).isEqualTo(7L)
		}
		assertThat(stored("150", "VARCHAR(9)")).isEqualTo("150")
		assertThat(stored(150, "TEXT")).isEqualTo("150")
		assertThat(stored(1.5, "TEXT")).isEqualTo(1.5)
		assertThat(stored("150", "BLOB")).isEqualTo("150")
		assertThat(stored("150", null)).isEqualTo("150")
		// The value alone, by its number, stays as the app gave it.
		assertThat(bind("?2", 0, "150", type = "INTEGER")).containsExactly("150")
	}
}
