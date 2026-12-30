package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class EarlyPragmasTest {
	@Test
	fun aSettingChangedAtCompileTimeIsNamed() {
		for (sql in listOf(
			"PRAGMA cache_size = 1234",
			"pragma Cache_Size(1234)",
			" -- why; it's slow\n /* PRAGMA user_version = 1 */ PRAGMA/**/main . \"cache_size\"=1234;",
			"EXPLAIN PRAGMA cache_size=1",
			"explain query plan pragma [cache_size] = 1",
		)) {
			assertThat(EarlyPragmas.changedBy(sql)).isEqualTo("cache_size")
		}
	}

	@Test
	fun otherStatementsChangeNothingEarly() {
		for (sql in listOf(
			"PRAGMA cache_size",
			"PRAGMA user_version = 3",
			"PRAGMA journal_mode = WAL",
			"PRAGMA table_info(cache_size)",
			"SELECT 'PRAGMA cache_size = 1'",
			"-- PRAGMA cache_size = 1",
			"UPDATE t SET cache_size = 1",
		)) {
			assertThat(EarlyPragmas.changedBy(sql)).isNull()
		}
	}

	@Test
	fun aLongCommentDoesNotOverflowTheStack() {
		val comments = "/* ${"* x ".repeat(100_000)}*/ ".repeat(3) + "-- ${"y".repeat(100_000)}\n"
		assertThat(EarlyPragmas.changedBy(comments + "PRAGMA foreign_keys = ON")).isEqualTo("foreign_keys")
	}
}
