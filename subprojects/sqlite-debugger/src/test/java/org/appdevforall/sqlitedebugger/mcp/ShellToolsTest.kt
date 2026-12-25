package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.engine.AppConnection
import org.appdevforall.sqlitedebugger.engine.FakeDebugEngine
import org.appdevforall.sqlitedebugger.engine.IndexSuggestions
import org.appdevforall.sqlitedebugger.engine.QueryLimits
import org.appdevforall.sqlitedebugger.engine.QueryResult
import org.appdevforall.sqlitedebugger.engine.StatementSuggestion
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sqlite3 shell tools (ADFA-7301): suggest_indexes, lint_foreign_keys, dump, export, and get_stats' .dbinfo fields. */
class ShellToolsTest {
	private val engine = FakeDebugEngine().also { it.appConnections += AppConnection(1, "/data/a.db", false, false, 1, 5) }
	private val tools = DatabaseTools(engine, null, { 1_000_000L })
	private val seen = mutableListOf<Pair<String, List<Any?>>>()

	private fun call(
		name: String,
		args: JSONObject,
	): JSONObject {
		val protocol = McpProtocol(tools.tools(), "test", { "s" }, 4)
		val init =
			JSONObject()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize")
				.put("params", JSONObject().put("protocolVersion", "2025-06-18"))
		val session = protocol.post(init.toString(), null, null).headers[McpProtocol.SESSION_HEADER]!!
		val request =
			JSONObject()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "tools/call")
				.put("params", JSONObject().put("name", name).put("arguments", args))
		return JSONObject(protocol.post(request.toString(), session, null).body!!).getJSONObject("result")
	}

	private fun ok(
		name: String,
		args: JSONObject = JSONObject(),
	): JSONObject {
		val r = call(name, args.put("database", "/data/a.db"))
		assertFalse(r.toString(), r.getBoolean("isError"))
		return r.getJSONObject("structuredContent")
	}

	private fun error(
		name: String,
		args: JSONObject,
	): String {
		val r = call(name, args.put("database", "/data/a.db"))
		assertTrue(r.toString(), r.getBoolean("isError"))
		return r.getJSONArray("content").getJSONObject(0).getString("text")
	}

	private fun result(
		columns: List<String>,
		vararg rows: List<Any?>,
	) = QueryResult(columns, rows.toList(), 0, false)

	/** Answers by the first matching SQL prefix; anything else gets no rows. */
	private fun answer(vararg byPrefix: Pair<String, (List<Any?>) -> QueryResult>) {
		engine.answer = { _, _, sql, args ->
			seen += sql to args
			byPrefix.firstOrNull { sql.startsWith(it.first) }?.second?.invoke(args) ?: QueryResult(emptyList(), emptyList(), 0, false)
		}
	}

	private fun JSONArray.strings() = (0 until length()).map { getString(it) }

	/** A WITHOUT ROWID key column in a dump's INSERT SELECT: TEXT as its bytes, then whether it was TEXT. */
	private fun key(column: String) =
		"CASE WHEN typeof(\"$column\") = 'text' THEN CAST(\"$column\" AS BLOB) ELSE \"$column\" END, typeof(\"$column\") = 'text'"

	/** A column's value in a dump's INSERT (dumpWritesTextWithANulAsItsBytes). */
	private fun value(column: String) =
		"CASE WHEN typeof(\"$column\") = 'text' AND instr(\"$column\", char(0)) " +
			"THEN 'CAST(X''' || hex(\"$column\") || ''' AS TEXT)' ELSE quote(\"$column\") END"

	@Test fun suggestIndexesSplitsTheReportIntoLines() {
		engine.suggestAnswer = { path, sql ->
			assertEquals("/data/a.db", path)
			assertEquals("SELECT * FROM t WHERE a = 1", sql)
			IndexSuggestions(
				"CREATE INDEX t_idx_1 ON t(a); -- stat1: 10 1\n",
				listOf(StatementSuggestion(sql, "CREATE INDEX t_idx_1 ON t(a);\n", "SEARCH t USING INDEX t_idx_1 (a=?)\n")),
			)
		}
		val r = ok("suggest_indexes", JSONObject().put("sql", "SELECT * FROM t WHERE a = 1"))
		val st = r.getJSONArray("statements").getJSONObject(0)
		assertEquals("SELECT * FROM t WHERE a = 1", st.getString("sql"))
		assertEquals(listOf("CREATE INDEX t_idx_1 ON t(a);"), st.getJSONArray("indexes").strings())
		assertEquals(listOf("SEARCH t USING INDEX t_idx_1 (a=?)"), st.getJSONArray("plan").strings())
		assertEquals(listOf("CREATE INDEX t_idx_1 ON t(a); -- stat1: 10 1"), r.getJSONArray("candidates").strings())
	}

	@Test fun suggestIndexesSamplesOnlyWhenAsked() {
		ok("suggest_indexes", JSONObject().put("sql", "SELECT 1"))
		assertEquals(0, engine.lastSample)
		ok("suggest_indexes", JSONObject().put("sql", "SELECT 1").put("sample", 25))
		assertEquals(25, engine.lastSample)
		assertTrue(error("suggest_indexes", JSONObject().put("sql", "SELECT 1").put("sample", 101)).contains("between 0 and 100"))
		assertTrue(error("suggest_indexes", JSONObject().put("sql", "SELECT 1").put("sample", -1)).contains("between 0 and 100"))
		val description = tools.tools().single { it.name == "suggest_indexes" }.description
		for (text in listOf("sample 0", "1.5 s", "explain_query_plan")) assertTrue(text, description.contains(text))
	}

	@Test fun suggestIndexesWithNothingToSuggestHasEmptyLists() {
		engine.suggestAnswer = { _, sql -> IndexSuggestions(null, listOf(StatementSuggestion(sql, null, null))) }
		val st = ok("suggest_indexes", JSONObject().put("sql", "SELECT 1")).getJSONArray("statements").getJSONObject(0)
		assertEquals(0, st.getJSONArray("indexes").length())
		assertEquals(0, st.getJSONArray("plan").length())
		error("suggest_indexes", JSONObject())
	}

	@Test fun lintForeignKeysReportsWhichKeysAnIndexCovers() {
		answer(
			"SELECT s.name, f.id" to {
				result(
					listOf("name", "id", "table", "from", "to"),
					listOf("lines", 0L, "orders", "order_id", "id"),
					listOf("notes", 0L, "orders", "order_id", null),
					listOf("pairs", 0L, "pk2", "a", "x"),
					listOf("pairs", 0L, "pk2", "b", "y"),
					listOf("pairs", 1L, "orders", "id", "id"),
				)
			},
			"SELECT name FROM pragma_table_info" to { args ->
				assertEquals(listOf<Any?>("orders"), args)
				result(listOf("name"), listOf("id"))
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"lines\"" to {
				result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SCAN lines"))
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"notes\"" to {
				result(
					listOf("id", "parent", "notused", "detail"),
					listOf(3L, 0L, 0L, "SEARCH notes USING COVERING INDEX notes_order (order_id=?)"),
				)
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"pairs\" WHERE \"pairs\".\"a\"=? AND" to {
				result(
					listOf("id", "parent", "notused", "detail"),
					listOf(3L, 0L, 0L, "SEARCH pairs USING COVERING INDEX pairs_ab (a=? AND b=?)"),
				)
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"pairs\" WHERE \"pairs\".\"id\"" to {
				result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SEARCH pairs USING INTEGER PRIMARY KEY (rowid=?)"))
			},
		)
		val r = ok("lint_foreign_keys")
		val keys = r.getJSONArray("foreign_keys")
		assertEquals(4, keys.length())
		val lines = keys.getJSONObject(0)
		assertFalse(lines.getBoolean("covered"))
		assertEquals("CREATE INDEX \"lines_order_id\" ON \"lines\"(\"order_id\");", lines.getString("create_index"))
		val notes = keys.getJSONObject(1)
		assertTrue(notes.getBoolean("covered"))
		assertFalse(notes.has("create_index"))
		assertEquals(
			"a key naming no parent column takes the parent's primary key",
			listOf("id"),
			notes.getJSONArray("parent_columns").strings(),
		)
		val pairs = keys.getJSONObject(2)
		assertEquals(listOf("a", "b"), pairs.getJSONArray("child_columns").strings())
		assertEquals(listOf("x", "y"), pairs.getJSONArray("parent_columns").strings())
		assertTrue("a two-column key is one key", pairs.getBoolean("covered"))
		assertTrue("an INTEGER PRIMARY KEY covers it", keys.getJSONObject(3).getBoolean("covered"))
		assertEquals(1, r.getInt("uncovered"))
		val eqp = seen.single { it.first.startsWith("EXPLAIN QUERY PLAN SELECT 1 FROM \"pairs\" WHERE \"pairs\".\"a\"") }
		assertEquals("EXPLAIN QUERY PLAN SELECT 1 FROM \"pairs\" WHERE \"pairs\".\"a\"=? AND \"pairs\".\"b\"=?", eqp.first)
		assertEquals(listOf(null, null), eqp.second)
	}

	@Test fun lintLeavesOutTheLastKeyWhenTheListIsCut() {
		// 1001 columns: key a has 997 of them, key b has 4, and the engine returns the first 1000, so b has only 3
		val columns = listOf("name", "id", "table", "from", "to")
		val all = (1..997).map { listOf("a", 0L, "p", "c$it", "k$it") } + (1..4).map { listOf("b", 0L, "p", "d$it", "m$it") }
		answer(
			"SELECT s.name, f.id" to { QueryResult(columns, all, 0, false) },
			"EXPLAIN QUERY PLAN SELECT 1 FROM" to {
				result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SEARCH t USING INTEGER PRIMARY KEY (rowid=?)"))
			},
		)
		val r = ok("lint_foreign_keys")
		assertTrue(r.getBoolean("truncated"))
		val keys = r.getJSONArray("foreign_keys")
		assertEquals(1, keys.length())
		assertEquals("a", keys.getJSONObject(0).getString("child_table"))
		assertEquals(997, keys.getJSONObject(0).getJSONArray("child_columns").length())
		assertTrue("no check ran on the partial key", seen.none { it.first.startsWith("EXPLAIN QUERY PLAN SELECT 1 FROM \"b\"") })
	}

	@Test fun lintCountsAWithoutRowidPrimaryKeyThatStartsWithTheKey() {
		// The plans are SQLite 3.49.1's for ch2(x, y, PRIMARY KEY(x, y)) and ch3(x, y, z, PRIMARY KEY(x, z)), both
		// WITHOUT ROWID, each with FOREIGN KEY(x, y) REFERENCES p(a, b).
		answer(
			"SELECT s.name, f.id" to {
				result(
					listOf("name", "id", "table", "from", "to"),
					listOf("ch2", 0L, "p", "x", "a"),
					listOf("ch2", 0L, "p", "y", "b"),
					listOf("ch3", 0L, "p", "x", "a"),
					listOf("ch3", 0L, "p", "y", "b"),
				)
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"ch2\"" to {
				result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SEARCH ch2 USING PRIMARY KEY (x=? AND y=?)"))
			},
			"EXPLAIN QUERY PLAN SELECT 1 FROM \"ch3\"" to {
				result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SEARCH ch3 USING PRIMARY KEY (x=?)"))
			},
		)
		val keys = ok("lint_foreign_keys").getJSONArray("foreign_keys")
		assertTrue("a primary key on both columns covers the key", keys.getJSONObject(0).getBoolean("covered"))
		assertFalse("one that covers only x does not", keys.getJSONObject(1).getBoolean("covered"))
		assertTrue(keys.getJSONObject(1).has("create_index"))
	}

	@Test fun lintGlobFailsWhenTheIndexCoversOnlySomeColumns() {
		assertTrue(ShellFormat.globMatches("SEARCH t USING COVERING INDEX*(*=? AND *=?)", "SEARCH t USING COVERING INDEX i (a=? AND b=?)"))
		assertFalse(ShellFormat.globMatches("SEARCH t USING COVERING INDEX*(*=? AND *=?)", "SEARCH t USING COVERING INDEX i (a=?)"))
		assertFalse(ShellFormat.globMatches("SEARCH t USING COVERING INDEX*(*=?)", "SCAN t"))
		assertTrue("* also spans parentheses", ShellFormat.globMatches("a*b", "a(x)b"))
		assertTrue("regex characters are literal", ShellFormat.globMatches("SEARCH t.x+ USING*", "SEARCH t.x+ USING y"))
		assertFalse(ShellFormat.globMatches("SEARCH t.x+ USING*", "SEARCH tax USING y"))
		assertTrue("? is one character, not one UTF-16 unit", ShellFormat.globMatches("a?b", "a\uD83D\uDE00b"))
		assertTrue(ShellFormat.globMatches("*", ""))
		assertFalse(ShellFormat.globMatches("?", ""))
	}

	@Test fun lintGlobIsFastForAWideKeyThatDoesNotMatch() {
		// CodeRabbit on #2323: the regex the glob was turned into backtracked through every split between its stars, about
		// 1 s at 24 columns and longer than 2 minutes at 64. The plan names one column fewer than the key.
		val columns = 64
		val glob = "SEARCH c USING COVERING INDEX*(" + List(columns) { "*=?" }.joinToString(" AND ") + ")"
		val plan = "SEARCH c USING COVERING INDEX i (" + List(columns - 1) { "c$it=?" }.joinToString(" AND ") + ")"
		val start = System.nanoTime()
		assertFalse(ShellFormat.globMatches(glob, plan))
		val ms = (System.nanoTime() - start) / 1_000_000
		println("globMatches, $columns columns, no match: $ms ms")
		assertTrue("took $ms ms", ms < 1000)
		assertTrue(ShellFormat.globMatches(glob, plan.dropLast(1) + " AND c63=?)"))
	}

	private fun dumpSchema(
		tables: List<List<Any?>>,
		others: List<List<Any?>> = emptyList(),
		rows: (table: String, offset: Int) -> List<String> = { _, _ -> emptyList() },
		xinfo: Map<String, List<List<Any?>>> = emptyMap(),
		withoutRowid: Set<String> = emptySet(),
		tablesCut: Set<Long> = emptySet(),
		othersCut: Set<Long> = emptySet(),
		shadows: List<String> = emptyList(),
		encoding: String = "UTF-8",
		nulCut: Set<String> = emptySet(),
		primaryKeys: Map<String, List<List<Any?>>> = emptyMap(),
	) {
		engine.answer = { _, _, sql, args ->
			seen += sql to args
			when {
				sql == "PRAGMA encoding" -> {
					result(listOf("encoding"), listOf(encoding))
				}

				sql.startsWith("SELECT name, sql FROM sqlite_master") -> {
					QueryResult(
						listOf("name", "sql"),
						tables.filter { args.isEmpty() || it[0] in args },
						tablesCut.size,
						false,
						tablesCut,
					)
				}

				sql.startsWith("SELECT sql FROM sqlite_master") -> {
					QueryResult(listOf("sql"), others, othersCut.size, false, othersCut)
				}

				sql.startsWith("SELECT name, hidden FROM pragma_table_xinfo") -> {
					QueryResult(listOf("name", "hidden"), xinfo[args[0]] ?: listOf(listOf("a", 0L)), 0, false)
				}

				sql.startsWith("SELECT name FROM pragma_table_list") -> {
					// type 'shadow', named after the virtual table (args[0]) and "_"
					QueryResult(listOf("name"), shadows.filter { it.startsWith("${args[0]}_") }.map { listOf(it) }, 0, false)
				}

				sql.startsWith("SELECT wr FROM pragma_table_list") -> {
					QueryResult(listOf("wr"), listOf(listOf(if (args[0] in withoutRowid) 1L else 0L)), 0, false)
				}

				sql.startsWith("SELECT x.name, x.coll, x.desc FROM pragma_index_list") -> {
					QueryResult(listOf("name", "coll", "desc"), primaryKeys[args[0]] ?: listOf(listOf("a", "BINARY", 0L)), 0, false)
				}

				sql.startsWith("SELECT 'INSERT INTO ") -> {
					val table = Regex("FROM \"([^\"]*)\"").findAll(sql).last().groupValues[1]
					insertRows(sql, args, rows(table, 0), if (encoding == "UTF-8") null else nulCut)
				}

				else -> {
					QueryResult(emptyList(), emptyList(), 0, false)
				}
			}
		}
	}

	/**
	 * The rows of a dump's INSERT SELECT: each statement, its NUL flag from a UTF-16 database ([nulCut] not null), then
	 * one key value per ORDER BY term, the statement's position from 1, unless [offsetPaged]; with key arguments, only
	 * the rows past the first of them, as `WHERE key > ?` reads. A WITHOUT ROWID key column (read as its bytes when TEXT)
	 * takes two columns, the value and whether it was TEXT (here never).
	 */
	private fun insertRows(
		sql: String,
		args: List<Any?>,
		statements: List<String>,
		nulCut: Set<String>? = null,
		offsetPaged: Boolean = false,
	): QueryResult {
		val keys = if (offsetPaged || " ORDER BY " !in sql) 0 else sql.substringAfter(" ORDER BY ").split(", ").size
		val anyType = sql.split(" AS BLOB) ELSE ").size - 1

		fun key(position: Long) = List(anyType) { listOf(position, 0L) }.flatten() + List(keys - anyType) { position }
		val past = (args.firstOrNull() as? Long) ?: 0L
		val rows =
			statements.mapIndexedNotNull { i, st ->
				val position = i + 1L
				if (position <= past) return@mapIndexedNotNull null
				listOf(st) + (if (nulCut != null) listOf(if (st in nulCut) 1L else 0L) else emptyList()) + key(position)
			}
		val columns = listOf("s") + (if (nulCut != null) listOf("nul") else emptyList()) + List(keys + anyType) { "k$it" }
		return QueryResult(columns, rows, 0, false)
	}

	@Test fun dumpWritesTheShellsOrder() {
		dumpSchema(
			tables =
				listOf(
					listOf("t", "CREATE TABLE t(a)"),
					listOf("sqlite_sequence", "CREATE TABLE sqlite_sequence(name,seq)"),
					listOf("sqlite_stat4", "CREATE TABLE sqlite_stat4(tbl,idx,neq,nlt,ndlt,sample)"),
				),
			others = listOf(listOf("CREATE INDEX ta ON t(a)"), listOf("CREATE VIEW v AS SELECT a FROM t")),
			rows = { table, _ ->
				if (table == "t") {
					listOf("INSERT INTO \"t\" VALUES(1);", "INSERT INTO \"t\" VALUES('x');")
				} else {
					listOf("INSERT INTO \"sqlite_sequence\" VALUES('t',2);")
				}
			},
		)
		val r = ok("dump")
		assertEquals(
			listOf(
				"PRAGMA foreign_keys=OFF;",
				"BEGIN TRANSACTION;",
				"CREATE TABLE t(a);",
				"INSERT INTO \"t\" VALUES(1);",
				"INSERT INTO \"t\" VALUES('x');",
				"DELETE FROM sqlite_sequence;",
				"INSERT INTO \"sqlite_sequence\" VALUES('t',2);",
				"CREATE INDEX ta ON t(a);",
				"CREATE VIEW v AS SELECT a FROM t;",
				"COMMIT;",
			),
			r.getJSONArray("sql").strings(),
		)
		assertTrue(r.getBoolean("complete"))
		assertTrue(r.isNull("next_cursor"))
		assertEquals(0, r.getJSONArray("truncated_statements").length())
		val select = seen.first { it.first.startsWith("SELECT 'INSERT INTO ") }.first
		assertEquals("SELECT 'INSERT INTO \"t\" VALUES(' || ${value("a")} || ');', _rowid_ FROM \"t\" ORDER BY _rowid_", select)
	}

	@Test fun dumpLeavesGeneratedColumnsOutAndOrdersAWithoutRowidTableByItsPrimaryKey() {
		dumpSchema(
			tables = listOf(listOf("g", "CREATE TABLE g(a, b AS (a + 1), c)")),
			xinfo = mapOf("g" to listOf(listOf("a", 0L), listOf("b", 2L), listOf("c", 0L))),
			withoutRowid = setOf("g"),
		)
		ok("dump")
		val select = seen.first { it.first.startsWith("SELECT 'INSERT INTO ") }.first
		assertEquals(
			"SELECT 'INSERT INTO \"g\"(\"a\",\"c\") VALUES(' || ${value("a")} || ',' || ${value("c")} || ');', ${key("a")} " +
				"FROM \"g\" ORDER BY \"a\" COLLATE \"BINARY\"",
			select,
		)
	}

	@Test fun dumpJoinsTheColumnsOfAWideTableInGroupsOfAHundred() {
		fun select(columns: Int): String {
			seen.clear()
			dumpSchema(
				tables = listOf(listOf("w", "CREATE TABLE w(...)")),
				xinfo = mapOf("w" to (1..columns).map { listOf("c$it", 0L) }),
			)
			ok("dump")
			return seen.first { it.first.startsWith("SELECT 'INSERT INTO ") }.first
		}

		fun chain(columns: IntRange) = columns.joinToString(" || ',' || ") { value("c$it") }

		fun expected(values: String) = "SELECT 'INSERT INTO \"w\" VALUES(' || $values || ');', _rowid_ FROM \"w\" ORDER BY _rowid_"
		// One chain of || is refused past about 500 columns ("Expression tree is too large (maximum depth 1000)"),
		// SQLite 3.49.1; up to 100 columns the SELECT is as before, then each group of 100 is a chain of its own.
		assertEquals(expected(chain(1..100)), select(100))
		assertEquals(expected("(${chain(1..100)}) || ',' || (${chain(101..101)})"), select(101))
		assertEquals(
			expected((0 until 20).joinToString(" || ',' || ") { "(${chain(it * 100 + 1..it * 100 + 100)})" }),
			select(2000),
		)
	}

	@Test fun dumpWritesAVirtualTableIntoTheSchemaAsTheShellDoes() {
		dumpSchema(
			tables =
				listOf(
					listOf("docs", "CREATE VIRTUAL TABLE docs USING fts5(body)"),
					listOf("docs_data", "CREATE TABLE 'docs_data'(id INTEGER PRIMARY KEY, block BLOB)"),
				),
		)
		val sql = ok("dump").getJSONArray("sql").strings()
		assertEquals("PRAGMA writable_schema=ON;", sql[2])
		assertEquals(
			"INSERT INTO sqlite_schema(type,name,tbl_name,rootpage,sql) " +
				"VALUES('table','docs','docs',0,'CREATE VIRTUAL TABLE docs USING fts5(body)');",
			sql[3],
		)
		assertEquals("CREATE TABLE 'docs_data'(id INTEGER PRIMARY KEY, block BLOB);", sql[4])
		assertEquals(listOf("PRAGMA writable_schema=OFF;", "COMMIT;"), sql.takeLast(2))
	}

	@Test fun dumpOfOneTableAsksOnlyForItsObjects() {
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)"), listOf("u", "CREATE TABLE u(b)")))
		val sql = ok("dump", JSONObject().put("table", "u")).getJSONArray("sql").strings()
		assertEquals(listOf("PRAGMA foreign_keys=OFF;", "BEGIN TRANSACTION;", "CREATE TABLE u(b);", "COMMIT;"), sql)
		val others = seen.single { it.first.startsWith("SELECT sql FROM sqlite_master") }.first
		assertTrue(others, others.contains("AND tbl_name COLLATE NOCASE IN (?)"))
		assertEquals("No table named \"zz\".", error("dump", JSONObject().put("table", "zz")))
	}

	@Test fun dumpOfAVirtualTableIncludesItsShadowTables() {
		dumpSchema(
			tables =
				listOf(
					listOf("docs", "CREATE VIRTUAL TABLE docs USING fts5(body)"),
					listOf("docs_data", "CREATE TABLE 'docs_data'(id INTEGER PRIMARY KEY, block BLOB)"),
					listOf("docs_idx", "CREATE TABLE 'docs_idx'(segid, term, pgno, PRIMARY KEY(segid, term)) WITHOUT ROWID"),
					listOf("other_data", "CREATE TABLE other_data(a)"),
				),
			others = listOf(listOf("CREATE INDEX docs_data_i ON docs_data(id)")),
			shadows = listOf("docs_data", "docs_idx", "other_data"),
			rows = { table, _ -> listOf("INSERT INTO \"$table\" VALUES(1);") },
		)
		val sql = ok("dump", JSONObject().put("table", "docs")).getJSONArray("sql").strings()
		assertEquals(
			listOf(
				"PRAGMA foreign_keys=OFF;",
				"BEGIN TRANSACTION;",
				"PRAGMA writable_schema=ON;",
				"INSERT INTO sqlite_schema(type,name,tbl_name,rootpage,sql) " +
					"VALUES('table','docs','docs',0,'CREATE VIRTUAL TABLE docs USING fts5(body)');",
				"CREATE TABLE 'docs_data'(id INTEGER PRIMARY KEY, block BLOB);",
				"INSERT INTO \"docs_data\" VALUES(1);",
				"CREATE TABLE 'docs_idx'(segid, term, pgno, PRIMARY KEY(segid, term)) WITHOUT ROWID;",
				"INSERT INTO \"docs_idx\" VALUES(1);",
				"CREATE INDEX docs_data_i ON docs_data(id);",
				"PRAGMA writable_schema=OFF;",
				"COMMIT;",
			),
			sql,
		)
		val others = seen.single { it.first.startsWith("SELECT sql FROM sqlite_master") }
		assertEquals(listOf<Any?>("docs", "docs_data", "docs_idx"), others.second)
		assertTrue(seen.any { it.first.startsWith("SELECT name FROM pragma_table_list") && it.first.contains("type = 'shadow'") })
	}

	@Test fun dumpOfAPlainTableDoesNotLookForShadowTables() {
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)")), shadows = listOf("t_data"))
		ok("dump", JSONObject().put("table", "t"))
		assertTrue(seen.none { it.first.contains("'shadow'") })
	}

	@Test fun dumpPagesAtTheStatementLimitAndResumesAfterTheLastRowsKey() {
		val all = (1..1500).map { "INSERT INTO \"t\" VALUES($it);" }
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)")), rows = { _, _ -> all })
		val first = ok("dump")
		val firstSql = first.getJSONArray("sql").strings()
		assertEquals(DatabaseTools.MAX_ROWS, firstSql.size)
		assertFalse(first.getBoolean("complete"))
		assertEquals("INSERT INTO \"t\" VALUES(997);", firstSql.last())
		seen.clear()
		val second = ok("dump", JSONObject().put("cursor", first.getString("next_cursor")))
		val secondSql = second.getJSONArray("sql").strings()
		assertEquals("INSERT INTO \"t\" VALUES(998);", secondSql.first())
		assertEquals("COMMIT;", secondSql.last())
		assertTrue(second.getBoolean("complete"))
		assertEquals(1500 + 4, firstSql.size + secondSql.size)
		// The next page seeks past the last row's rowid: skipping 997 rows by offset built each one's INSERT text, so a
		// dump's pages grew with their position, and on a big non-WAL table each reached the time limit.
		val page = seen.single { it.first.startsWith("SELECT 'INSERT INTO ") }
		assertEquals(
			"SELECT 'INSERT INTO \"t\" VALUES(' || ${value("a")} || ');', _rowid_ FROM \"t\" WHERE _rowid_ > ? ORDER BY _rowid_",
			page.first,
		)
		assertEquals(listOf<Any?>(997L), page.second)
		assertTrue(error("dump", JSONObject().put("cursor", "x")).contains("next_cursor"))
	}

	@Test fun dumpRefusesACursorOfTheOlderFormOrForAnotherSchema() {
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)")))
		// "unit.offset" counted rows to skip; read as a key it would start the table at another row
		assertTrue(error("dump", JSONObject().put("cursor", "2.997")).contains("older version of dump"))
		// a key for a statement step, or a key of another length than the table's
		val fixed =
			JSONObject()
				.put("v", 2)
				.put("unit", 0)
				.put("after", JSONArray().put("i1"))
				.toString()
		assertTrue(error("dump", JSONObject().put("cursor", fixed)).contains("schema changed"))
		val long =
			JSONObject()
				.put("v", 2)
				.put("unit", 2)
				.put("after", JSONArray().put("i1").put("i2"))
				.toString()
		assertTrue(error("dump", JSONObject().put("cursor", long)).contains("schema changed"))
		val both =
			JSONObject()
				.put("v", 2)
				.put("unit", 3)
				.put("offset", 0)
				.put("after", JSONArray().put("i1"))
				.toString()
		assertTrue(error("dump", JSONObject().put("cursor", both)).contains("next_cursor"))
		assertTrue(
			error(
				"dump",
				JSONObject().put(
					"cursor",
					JSONObject()
						.put("v", 3)
						.put("unit", 0)
						.put("offset", 0)
						.toString(),
				),
			).contains("next_cursor"),
		)
	}

	/** Answers dump's INSERT SELECT with [rows] (args: the bound key; empty on a table's first page), recording it in seen. */
	private fun answerInserts(rows: (sql: String, args: List<Any?>) -> QueryResult) {
		engine.answer.let { base ->
			engine.answer = { path, writable, sql, args ->
				if (sql.startsWith("SELECT 'INSERT INTO ")) {
					seen += sql to args
					rows(sql, args)
				} else {
					base(path, writable, sql, args)
				}
			}
		}
	}

	private fun inserts() = seen.filter { it.first.startsWith("SELECT 'INSERT INTO ") }

	@Test fun dumpPagesAWithoutRowidTableByItsPrimaryKeyWithItsCollationsAndTypes() {
		dumpSchema(
			tables = listOf(listOf("w", "CREATE TABLE w(a, b, c, PRIMARY KEY(a COLLATE NOCASE, b)) WITHOUT ROWID")),
			xinfo = mapOf("w" to listOf(listOf("a", 0L), listOf("b", 0L), listOf("c", 0L))),
			withoutRowid = setOf("w"),
			primaryKeys = mapOf("w" to listOf(listOf("a", "NOCASE", 0L), listOf("b", "BINARY", 0L))),
		)
		val blob = byteArrayOf(0, 1, -1)
		// each key column, then whether it was TEXT (read as its bytes)
		val rows = listOf(listOf<Any?>("INSERT 1;", "x\"y".toByteArray(), 1L, blob, 0L), listOf<Any?>("INSERT 2;", 2.5, 0L, 7L, 0L))
		answerInserts { _, args -> QueryResult(listOf("s", "a", "at", "b", "bt"), rows.drop(if (args.isEmpty()) 0 else 1), 0, false) }
		val order = "\"a\" COLLATE \"NOCASE\", \"b\" COLLATE \"BINARY\""
		ok("dump")
		assertTrue(inserts().last().first.endsWith(", ${key("a")}, ${key("b")} FROM \"w\" ORDER BY $order"))
		// a cursor after the first row binds its values with their types: TEXT as its bytes, cast back to TEXT, and a BLOB
		val after =
			JSONObject()
				.put("v", 2)
				.put("unit", 2)
				.put("after", JSONArray().put("t782279").put("b0001ff"))
				.toString()
		seen.clear()
		val r = ok("dump", JSONObject().put("cursor", after))
		val page = inserts().single()
		assertTrue(
			page.first,
			page.first.endsWith(
				"FROM \"w\" WHERE (\"a\", \"b\") > (CAST(? AS TEXT) COLLATE \"NOCASE\", ? COLLATE \"BINARY\") ORDER BY $order",
			),
		)
		assertTrue((page.second[0] as ByteArray).contentEquals("x\"y".toByteArray()))
		assertTrue((page.second[1] as ByteArray).contentEquals(blob))
		assertEquals("INSERT 2;", r.getJSONArray("sql").getString(0))
		assertTrue(r.getBoolean("complete"))
	}

	@Test fun dumpOfACursorReadsBackEveryTypeOfKey() {
		// The keys a page ends on come back from the cursor as the same values: what next_cursor wrote is bound as is.
		// TEXT comes as its bytes, so invalid UTF-8 (0x80), which a String would turn into U+FFFD, is kept.
		dumpSchema(
			tables = listOf(listOf("w", "CREATE TABLE w(a, b, c, d, e, PRIMARY KEY(a, b, c, d, e)) WITHOUT ROWID")),
			withoutRowid = setOf("w"),
			primaryKeys = mapOf("w" to listOf("a", "b", "c", "d", "e").map { listOf(it, "BINARY", 0L) }),
		)
		val text = byteArrayOf(-128, 'a'.code.toByte())
		val blob = byteArrayOf(-128, 127)
		val key = listOf<Any?>(Long.MIN_VALUE, 0L, 0.1, 0L, text, 1L, blob, 0L, null, 0L)
		// the row limit is reached: the first page ends on the last row
		answerInserts { _, args ->
			val rows = if (args.isEmpty()) List(DatabaseTools.MAX_ROWS) { listOf<Any?>("INSERT;") + key } else emptyList()
			QueryResult(listOf("s") + List(10) { "k$it" }, rows, 0, false)
		}
		val first = ok("dump")
		assertFalse(first.getBoolean("complete"))
		seen.clear()
		ok("dump", JSONObject().put("cursor", first.getString("next_cursor")))
		val (sql, bound) = inserts().single()
		assertTrue(sql, sql.contains("> (? COLLATE \"BINARY\", ? COLLATE \"BINARY\", CAST(? AS TEXT) COLLATE \"BINARY\", ? COLLATE"))
		assertEquals(Long.MIN_VALUE, bound[0])
		assertEquals(0.1, bound[1])
		assertTrue((bound[2] as ByteArray).contentEquals(text))
		assertTrue((bound[3] as ByteArray).contentEquals(blob))
		assertNull(bound[4])
	}

	@Test fun dumpReadsAKeyWholeAndNeedsItWholeOnlyToPage() {
		// A BLOB key over MAX_BLOB_BYTES (1 KiB) was cut, and the cut refused the dump on every page.
		dumpSchema(
			tables = listOf(listOf("k", "CREATE TABLE k(h BLOB PRIMARY KEY, v) WITHOUT ROWID")),
			xinfo = mapOf("k" to listOf(listOf("h", 0L), listOf("v", 0L))),
			withoutRowid = setOf("k"),
			primaryKeys = mapOf("k" to listOf(listOf("h", "BINARY", 0L))),
		)
		val row = listOf<Any?>("INSERT;", ByteArray(16), 0L)
		// the key (cell 1) cut on the last row of the table: no page starts after it
		answerInserts { _, _ -> QueryResult(listOf("s", "h", "ht"), listOf(row), 1, false, setOf(1L)) }
		assertTrue(ok("dump").getBoolean("complete"))
		val limits = engine.queries.last { it.first.startsWith("SELECT 'INSERT INTO ") }.second
		assertEquals(DatabaseTools.DUMP_STATEMENT_BYTES, limits.maxBlobBytes)
		// the key cut on a page's last row, with more rows to come: the next page could not start after it
		answerInserts { _, _ ->
			val lastKey = (DatabaseTools.MAX_ROWS - 4) * 3 + 1L
			QueryResult(listOf("s", "h", "ht"), List(DatabaseTools.MAX_ROWS) { row }, 1, false, setOf(lastKey))
		}
		val message = error("dump", JSONObject())
		assertTrue(message, message.contains("primary key value longer than 4 MiB"))
	}

	@Test fun dumpPagesAMixedDirectionKeyOneColumnAtATime() {
		// PRIMARY KEY(a, b DESC): a row value in one order would not match the index, and SQLite would sort each run of
		// equal a (on a big run, past the non-WAL cap on the first page)
		dumpSchema(
			tables = listOf(listOf("m", "CREATE TABLE m(a, b, PRIMARY KEY(a, b DESC)) WITHOUT ROWID")),
			xinfo = mapOf("m" to listOf(listOf("a", 0L), listOf("b", 0L))),
			withoutRowid = setOf("m"),
			primaryKeys = mapOf("m" to listOf(listOf("a", "BINARY", 0L), listOf("b", "BINARY", 1L))),
		)
		val order = " ORDER BY \"a\" COLLATE \"BINARY\", \"b\" COLLATE \"BINARY\" DESC"
		val run = mutableListOf<List<Any?>>(listOf("INSERT (1,3);", 1L, 0L, 3L, 0L))
		answerInserts { sql, _ ->
			val rows = if ("\"b\" < ?" in sql) run else listOf(listOf<Any?>("INSERT (2,9);", 2L, 0L, 9L, 0L))
			QueryResult(listOf("s", "a", "at", "b", "bt"), rows, 0, false)
		}
		ok("dump")
		assertTrue(inserts().single().first.endsWith(order))
		seen.clear()
		val after =
			JSONObject()
				.put("v", 2)
				.put("unit", 2)
				.put("after", JSONArray().put("i1").put("i5"))
				.toString()
		val r = ok("dump", JSONObject().put("cursor", after))
		// the rest of the run of a = 1, then the rows past it, each a SEARCH of the index
		val queries = inserts()
		assertEquals(2, queries.size)
		val run1 = " WHERE \"a\" = ? COLLATE \"BINARY\" AND \"b\" < ? COLLATE \"BINARY\"$order"
		assertTrue(queries[0].first, queries[0].first.endsWith(run1))
		assertEquals(listOf<Any?>(1L, 5L), queries[0].second)
		assertTrue(queries[1].first, queries[1].first.endsWith(" WHERE \"a\" > ? COLLATE \"BINARY\"$order"))
		assertEquals(listOf<Any?>(1L), queries[1].second)
		assertEquals(listOf("INSERT (1,3);", "INSERT (2,9);", "COMMIT;"), r.getJSONArray("sql").strings())
		// a run that fills the page ends it there, with the cursor after its last row
		run.clear()
		run.addAll(List(DatabaseTools.MAX_ROWS) { listOf<Any?>("INSERT (1,$it);", 1L, 0L, 4L - it, 0L) })
		seen.clear()
		val full = ok("dump", JSONObject().put("cursor", after))
		assertEquals(1, inserts().size)
		assertFalse(full.getBoolean("complete"))
		val next = JSONObject(full.getString("next_cursor")).getJSONArray("after").strings()
		assertEquals(listOf("i1", "i${4L - (DatabaseTools.MAX_ROWS - 1)}"), next)
	}

	@Test fun dumpPagesADescendingKeyBackwards() {
		dumpSchema(
			tables = listOf(listOf("d", "CREATE TABLE d(a, b, PRIMARY KEY(a DESC, b DESC)) WITHOUT ROWID")),
			xinfo = mapOf("d" to listOf(listOf("a", 0L), listOf("b", 0L))),
			withoutRowid = setOf("d"),
			primaryKeys = mapOf("d" to listOf(listOf("a", "BINARY", 1L), listOf("b", "BINARY", 1L))),
		)
		answerInserts { _, _ -> QueryResult(listOf("s", "a", "at", "b", "bt"), emptyList(), 0, false) }
		val after =
			JSONObject()
				.put("v", 2)
				.put("unit", 2)
				.put("after", JSONArray().put("i1").put("i5"))
				.toString()
		ok("dump", JSONObject().put("cursor", after))
		assertTrue(
			inserts().single().first.endsWith(
				" WHERE (\"a\", \"b\") < (? COLLATE \"BINARY\", ? COLLATE \"BINARY\") " +
					"ORDER BY \"a\" COLLATE \"BINARY\" DESC, \"b\" COLLATE \"BINARY\" DESC",
			),
		)
	}

	@Test fun dumpBindsATextKeyFromUtf16AsItsCodeUnits() {
		// A bound BLOB's CAST(? AS TEXT) reads UTF-8 whatever the database's encoding, so from UTF-16 the key's bytes are
		// bound as a String of their code units, a lone surrogate (D800) included.
		for ((encoding, hex) in listOf("UTF-16le" to "00d86100", "UTF-16be" to "d8000061")) {
			seen.clear()
			dumpSchema(
				tables = listOf(listOf("w", "CREATE TABLE w(a TEXT PRIMARY KEY) WITHOUT ROWID")),
				withoutRowid = setOf("w"),
				encoding = encoding,
			)
			answerInserts { _, _ -> QueryResult(listOf("s", "nul", "a", "at"), emptyList(), 0, false) }
			val after =
				JSONObject()
					.put("v", 2)
					.put("unit", 2)
					.put("after", JSONArray().put("t$hex"))
					.toString()
			ok("dump", JSONObject().put("cursor", after))
			val (sql, bound) = inserts().single()
			assertTrue(sql, sql.contains(" WHERE \"a\" > ? COLLATE \"BINARY\" ORDER BY "))
			assertEquals(encoding, "\uD800a", bound[0])
		}
	}

	@Test fun dumpRefusesAKeyWhoseCursorARequestCouldNotCarry() {
		// next_cursor holds the key as hex, and a request is refused past McpHttp.MAX_BODY_BYTES: a longer cursor could
		// never be sent back, so the dump stops with the limit named instead.
		dumpSchema(
			tables = listOf(listOf("k", "CREATE TABLE k(h BLOB PRIMARY KEY, v) WITHOUT ROWID")),
			xinfo = mapOf("k" to listOf(listOf("h", 0L), listOf("v", 0L))),
			withoutRowid = setOf("k"),
			primaryKeys = mapOf("k" to listOf(listOf("h", "BINARY", 0L))),
		)

		fun pageOf(keyBytes: Int): JSONObject {
			val row = listOf<Any?>("INSERT;", ByteArray(keyBytes), 0L)
			// more rows than a page holds: the page ends on a row, and next_cursor carries its key
			answerInserts { _, args ->
				QueryResult(listOf("s", "h", "ht"), if (args.isEmpty()) List(20) { row } else emptyList(), 0, false)
			}
			return call("dump", JSONObject().put("database", "/data/a.db"))
		}
		val limit = DatabaseTools.DUMP_MAX_CURSOR_CHARS
		val under = pageOf(limit / 2 - 100)
		assertFalse(under.toString().take(300), under.getBoolean("isError"))
		val cursor = under.getJSONObject("structuredContent").getString("next_cursor")
		assertTrue(JSONObject.quote(cursor).length <= limit)
		assertTrue(ok("dump", JSONObject().put("cursor", cursor)).getBoolean("complete"))
		val over = pageOf(limit / 2 + 1)
		assertTrue(over.getBoolean("isError"))
		val message = over.getJSONArray("content").getJSONObject(0).getString("text")
		assertTrue(message, message.contains("too long to page past") && message.contains("${McpHttp.MAX_BODY_BYTES / 1024} KiB"))
	}

	@Test fun dumpPagesByRowCountOnlyWhenColumnsTakeEveryRowidName() {
		val all = (1..1500).map { "INSERT INTO \"t\" VALUES($it);" }
		dumpSchema(
			tables = listOf(listOf("t", "CREATE TABLE t(_rowid_, ROWID, oid)")),
			xinfo = mapOf("t" to listOf(listOf("_rowid_", 0L), listOf("ROWID", 0L), listOf("oid", 0L))),
		)
		engine.answer.let { base ->
			engine.answer = { path, writable, sql, args ->
				if (sql.startsWith("SELECT 'INSERT INTO ")) {
					seen += sql to args
					insertRows(sql, args, all, offsetPaged = true)
				} else {
					base(path, writable, sql, args)
				}
			}
		}
		val first = ok("dump")
		assertTrue(seen.last().first.endsWith("');' FROM \"t\" ORDER BY _rowid_"))
		val second = ok("dump", JSONObject().put("cursor", first.getString("next_cursor")))
		assertEquals("INSERT INTO \"t\" VALUES(998);", second.getJSONArray("sql").getString(0))
		assertTrue(second.getBoolean("complete"))
	}

	@Test fun dumpReachesTheRowidByAnotherNameWhenAColumnTakesOne() {
		dumpSchema(
			tables = listOf(listOf("t", "CREATE TABLE t(_rowid_)")),
			xinfo = mapOf("t" to listOf(listOf("_ROWID_", 0L))),
		)
		ok("dump")
		assertTrue(seen.last { it.first.startsWith("SELECT 'INSERT INTO ") }.first.endsWith(", rowid FROM \"t\" ORDER BY rowid"))
	}

	@Test fun dumpListsACutStatement() {
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)")))
		engine.answer.let { base ->
			engine.answer = { path, writable, sql, args ->
				if (sql.startsWith("SELECT 'INSERT INTO ")) {
					QueryResult(
						listOf("s", "k"),
						listOf(listOf("INSERT INTO \"t\" VALUES(1);", 1L), listOf("INSERT INTO \"t\" VALUES('xx", 2L)),
						1,
						false,
						setOf(2L),
					)
				} else {
					base(path, writable, sql, args)
				}
			}
		}
		val r = ok("dump")
		assertEquals(
			listOf(4),
			(0 until r.getJSONArray("truncated_statements").length()).map { r.getJSONArray("truncated_statements").getInt(it) },
		)
	}

	@Test fun dumpReadsSchemaSqlWithTheStatementLimitAndListsACutOne() {
		// cut cells are row * columns + column: the table query has 2 columns, the others query 1
		dumpSchema(
			tables = listOf(listOf("t", "CREATE TABLE t(a, b"), listOf("u", "CREATE TABLE u(b)")),
			others = listOf(listOf("CREATE INDEX ok ON u(b)"), listOf("CREATE VIEW v AS SELECT 'x")),
			tablesCut = setOf(1L),
			othersCut = setOf(1L),
		)
		val r = ok("dump")
		val sql = r.getJSONArray("sql").strings()
		assertEquals("CREATE TABLE t(a, b;", sql[2])
		assertEquals("CREATE VIEW v AS SELECT 'x;", sql[sql.size - 2])
		assertEquals(listOf(2, sql.size - 2), (0 until 2).map { r.getJSONArray("truncated_statements").getInt(it) })
		assertEquals(2, r.getJSONArray("truncated_statements").length())
		val schemaQueries = engine.queries.filter { it.first.contains("FROM sqlite_master") }
		assertEquals(2, schemaQueries.size)
		for ((sqlText, limits) in schemaQueries) {
			assertEquals(sqlText, DatabaseTools.DUMP_STATEMENT_BYTES, limits.maxTextBytes)
		}
	}

	@Test fun dumpListsACutVirtualTableStatement() {
		dumpSchema(tables = listOf(listOf("docs", "CREATE VIRTUAL TABLE docs USING fts5(bo")), tablesCut = setOf(1L))
		val r = ok("dump")
		val cut = r.getJSONArray("truncated_statements")
		assertEquals(listOf(3), (0 until cut.length()).map { cut.getInt(it) })
	}

	@Test fun dumpSaysWhenTheSchemaPassesTheByteBudgetNotTheTableLimit() {
		val big = "x".repeat(3 * 1024 * 1024)
		engine.answer = { _, _, sql, _ ->
			if (sql.startsWith("SELECT name, sql")) {
				QueryResult(listOf("name", "sql"), listOf(listOf("a", big), listOf("b", big)), 0, false)
			} else {
				QueryResult(listOf("sql"), listOf(listOf(big), listOf(big)), 0, false)
			}
		}
		val message = error("dump", JSONObject())
		assertTrue(message, message.contains("MiB") && !message.contains("more than ${DatabaseTools.MAX_ROWS} tables"))
		engine.answer = { _, _, sql, _ ->
			if (sql.startsWith("SELECT name, sql")) {
				QueryResult(listOf("name", "sql"), listOf(listOf("a", "CREATE TABLE a(x)")), 0, false)
			} else {
				QueryResult(listOf("sql"), listOf(listOf(big), listOf(big)), 0, false)
			}
		}
		val others = error("dump", JSONObject())
		assertTrue(others, others.contains("MiB") && !others.contains("more than ${DatabaseTools.MAX_ROWS} indexes"))
	}

	@Test fun dumpStillSaysMoreThanTheTableLimitWhenRowsRunOut() {
		engine.answer = { _, _, sql, _ ->
			if (sql.startsWith("SELECT name, sql")) {
				QueryResult(listOf("name", "sql"), (1..1001).map { listOf("t$it", "CREATE TABLE t$it(a)") }, 0, false)
			} else {
				QueryResult(listOf("sql"), emptyList(), 0, false)
			}
		}
		assertTrue(error("dump", JSONObject()).contains("more than ${DatabaseTools.MAX_ROWS} tables"))
	}

	@Test fun exportWritesCsvAsTheShellDoes() {
		answer(
			"SELECT" to {
				result(
					listOf("id", "name,x", "b"),
					listOf(1L, "a\"b", byteArrayOf(1, -1)),
					listOf(2.5, "", null),
					listOf(Double.POSITIVE_INFINITY, "l1\nl2", "plain"),
				)
			},
		)
		val r = ok("export", JSONObject().put("sql", "SELECT").put("format", "csv"))
		assertEquals("id,\"name,x\",b\r\n1,\"a\"\"b\",01ff\r\n2.5,\"\",\r\n1e999,\"l1\nl2\",plain\r\n", r.getString("text"))
		assertEquals(3, r.getInt("row_count"))
		val page2 = ok("export", JSONObject().put("sql", "SELECT").put("format", "csv").put("offset", 1))
		assertFalse("no header past the first page", page2.getString("text").startsWith("id,"))
		val noHeader = ok("export", JSONObject().put("sql", "SELECT").put("format", "csv").put("header", false))
		assertTrue(noHeader.getString("text").startsWith("1,"))
	}

	@Test fun exportWritesInsertStatementsThatReadBackTheSame() {
		answer(
			"SELECT" to {
				result(
					listOf("a", "b", "c", "d"),
					listOf(1L, 2.0, "it's", byteArrayOf(0, 16)),
					listOf(null, Double.NaN, "", byteArrayOf()),
				)
			},
		)
		val r = ok("export", JSONObject().put("sql", "SELECT").put("format", "insert").put("table", "my \"t\""))
		assertEquals(
			"INSERT INTO \"my \"\"t\"\"\" VALUES(1,2.0,'it''s',X'0010');\nINSERT INTO \"my \"\"t\"\"\" VALUES(NULL,NULL,'',X'');\n",
			r.getString("text"),
		)
		assertEquals(
			"INSERT INTO \"table\" VALUES(1,2.0,'it''s',X'0010');",
			ok("export", JSONObject().put("sql", "SELECT").put("format", "insert")).getString("text").lines().first(),
		)
		assertTrue(error("export", JSONObject().put("sql", "SELECT").put("format", "json")).contains("csv or insert"))
	}

	private fun exportWith(columns: Int): QueryLimits {
		engine.answer = { _, _, _, _ -> QueryResult(List(columns) { "c$it" }, listOf(List(columns) { 1L }), 0, false) }
		engine.queries.clear()
		ok("export", JSONObject().put("sql", "SELECT a FROM t;\n").put("format", "csv"))
		return engine.queries.last().second
	}

	@Test fun exportLowersTheValueLimitForAWideResult() {
		val narrow = exportWith(3)
		assertEquals(DatabaseTools.EXPORT_VALUE_BYTES, narrow.maxTextBytes)
		assertEquals(DatabaseTools.EXPORT_VALUE_BYTES, narrow.maxBlobBytes)
		val sixtyFour = exportWith(64)
		assertEquals("64 columns of 64 KiB are the 4 MiB budget", DatabaseTools.EXPORT_VALUE_BYTES, sixtyFour.maxTextBytes)
		val wide = exportWith(100)
		assertEquals(DatabaseTools.MAX_TOTAL_BYTES / 100, wide.maxTextBytes)
		assertEquals(DatabaseTools.MAX_TOTAL_BYTES / 100, wide.maxBlobBytes)
		assertEquals(DatabaseTools.MAX_TOTAL_BYTES, wide.maxTotalBytes)
		val widest = exportWith(2000)
		assertEquals("never below query's TEXT limit", DatabaseTools.MAX_TEXT_BYTES, widest.maxTextBytes)
		assertEquals(DatabaseTools.MAX_TEXT_BYTES, widest.maxBlobBytes)
	}

	@Test fun exportCountsColumnsWithoutRunningTheStatement() {
		exportWith(3)
		val (probe, limits) = engine.queries.first()
		assertEquals("SELECT * FROM (\nSELECT a FROM t\n) LIMIT 0", probe)
		assertEquals(2, engine.queries.size)
		assertEquals("SELECT a FROM t;\n", engine.queries.last().first)
		assertTrue(limits.maxRows >= 1)
	}

	@Test fun exportAsksForTheFirstRowWhenTheStatementCannotBeWrapped() {
		engine.answer = { _, _, sql, _ ->
			if (sql.contains("LIMIT 0")) {
				throw org.appdevforall.sqlitedebugger.engine
					.DebugEngineException(1, "near \"(\": syntax error")
			}
			QueryResult(List(100) { "c$it" }, listOf(List(100) { 1L }), 0, false)
		}
		engine.queries.clear()
		ok("export", JSONObject().put("sql", "PRAGMA table_info(t)").put("format", "csv"))
		assertEquals(3, engine.queries.size)
		assertEquals("PRAGMA table_info(t)", engine.queries[1].first)
		assertEquals("the native engine refuses 0 rows", 1, engine.queries[1].second.maxRows)
		assertEquals(
			DatabaseTools.MAX_TOTAL_BYTES / 100,
			engine.queries
				.last()
				.second.maxTextBytes,
		)
	}

	@Test fun exportReportsTheStatementsOwnErrorWhenItDoesNotPrepare() {
		engine.answer = { _, _, _, _ ->
			throw org.appdevforall.sqlitedebugger.engine
				.DebugEngineException(1, "no such table: zz")
		}
		assertTrue(error("export", JSONObject().put("sql", "SELECT * FROM zz").put("format", "csv")).contains("no such table: zz"))
	}

	@Test fun exportReportsASyntaxErrorAsQueryDoes() {
		engine.answer = { _, _, _, _ ->
			throw org.appdevforall.sqlitedebugger.engine
				.DebugEngineException(1, "near \"SELEC\": syntax error")
		}
		val fromQuery = error("query", JSONObject().put("sql", "SELEC 1"))
		assertTrue(fromQuery, fromQuery.contains("near \"SELEC\": syntax error"))
		assertEquals(fromQuery, error("export", JSONObject().put("sql", "SELEC 1").put("format", "csv")))
	}

	@Test fun exportDoesNotRetryUnwrappedWhenTheProbeRunsOutOfTime() {
		engine.answer = { _, _, _, _ ->
			throw org.appdevforall.sqlitedebugger.engine
				.DebugEngineException(9, "interrupted")
		}
		engine.queries.clear()
		val message = error("export", JSONObject().put("sql", "SELECT a FROM t").put("format", "csv"))
		assertTrue(message, message.contains("interrupted"))
		assertEquals(1, engine.queries.size)
	}

	@Test fun exportUsesItsOwnValueLimitAndPassesArgs() {
		var limits: Any? = null
		engine.answer = { _, _, _, args ->
			limits = args
			result(listOf("a"), listOf(1L))
		}
		ok("export", JSONObject().put("sql", "SELECT :x").put("format", "csv").put("args", JSONObject().put("x", 5)))
		assertEquals(listOf<Any?>(5L), limits)
		assertEquals(listOf("x"), engine.lastArgNames)
	}

	@Test fun sqlLiteralsAndCsvFieldsRoundTrip() {
		assertEquals("0.1", ShellFormat.sqlLiteral(0.1))
		assertEquals("1.0E300", ShellFormat.sqlLiteral(1e300))
		assertEquals("-1e999", ShellFormat.sqlLiteral(Double.NEGATIVE_INFINITY))
		assertEquals("NULL", ShellFormat.sqlLiteral(Double.NaN))
		assertEquals("'a''b'", ShellFormat.sqlLiteral("a'b"))
		assertEquals("X'7f'", ShellFormat.sqlLiteral(byteArrayOf(127)))
		assertEquals("9223372036854775807", ShellFormat.sqlLiteral(Long.MAX_VALUE))
		assertEquals("", ShellFormat.csvField(null))
		assertEquals("\"\"", ShellFormat.csvField(""))
		assertEquals("a\rb".let { "\"$it\"" }, ShellFormat.csvField("a\rb"))
		// CodeRabbit on #2323: SQLite ends the SQL text at a NUL, so a string with one is its UTF-8 bytes cast to TEXT
		assertEquals("CAST(X'61006c27c3a9' AS TEXT)", ShellFormat.sqlLiteral("a\u0000l'\u00e9"))
	}

	@Test fun getStatsAddsTheDbinfoFields() {
		val page = ByteArray(4096)
		page[18] = 2
		page[19] = 2
		page[20] = 12
		page[27] = 9 // file change counter 9
		page[47] = 4 // schema format 4
		page[50] = 1 // default cache size 256
		page[96] = 0
		page[97] = 0x2f.toByte()
		page[98] = 0xc5.toByte()
		page[99] = 0x2c // 3_130_668: 3.49.1 is 3049001, any value round-trips
		answer(
			"PRAGMA user_version" to { result(listOf("v"), listOf(7L)) },
			"PRAGMA encoding" to { result(listOf("e"), listOf("UTF-8")) },
			"SELECT type, count(*)" to { result(listOf("type", "n", "size"), listOf("table", 3L, 120.0), listOf("index", 1L, 30.0)) },
			"SELECT data FROM sqlite_dbpage" to { result(listOf("data"), listOf(page)) },
		)
		val r = ok("get_stats")
		assertEquals(7, r.getInt("user_version"))
		assertEquals("UTF-8", r.getString("encoding"))
		assertEquals(3, r.getJSONObject("schema_objects").getInt("table"))
		assertEquals(0, r.getJSONObject("schema_objects").getInt("view"))
		assertEquals(150, r.getInt("schema_size"))
		val header = r.getJSONObject("header")
		assertEquals(2, header.getInt("write_format"))
		assertEquals(12, header.getInt("reserved_bytes"))
		assertEquals(9, header.getInt("file_change_counter"))
		assertEquals(4, header.getInt("schema_format"))
		assertEquals(256, header.getInt("default_cache_size"))
		assertEquals(0x2fc52cL, header.getLong("software_version"))
		assertFalse(r.has("header_unavailable"))
	}

	@Test fun getStatsKeepsTheCountsWhenTheDbinfoQueriesRunOutOfTime() {
		answer(
			"PRAGMA page_count" to { result(listOf("n"), listOf(10L)) },
			"PRAGMA page_size" to { result(listOf("n"), listOf(4096L)) },
			"SELECT name FROM sqlite_master" to { result(listOf("name"), listOf("t")) },
			"SELECT COUNT(*)" to { result(listOf("n"), listOf(5L)) },
			"PRAGMA schema_version" to {
				throw org.appdevforall.sqlitedebugger.engine
					.DebugEngineException(9, "interrupted")
			},
		)
		val r = ok("get_stats")
		assertEquals(10, r.getInt("page_count"))
		assertEquals(40960L, r.getLong("size_bytes"))
		assertEquals(5, r.getJSONObject("row_counts").getInt("t"))
		assertTrue(r.getString("dbinfo_unavailable"), r.getString("dbinfo_unavailable").contains("interrupted"))
		assertFalse(r.has("schema_objects"))
	}

	@Test fun getStatsSaysWhyTheHeaderIsMissingWithoutSqliteDbpage() {
		engine.answer = { _, _, sql, _ ->
			if (sql.contains("sqlite_dbpage")) {
				throw org.appdevforall.sqlitedebugger.engine
					.DebugEngineException(1, "no such table: sqlite_dbpage")
			}
			QueryResult(emptyList(), emptyList(), 0, false)
		}
		val r = ok("get_stats")
		assertFalse(r.has("header"))
		assertTrue(r.getString("header_unavailable"), r.getString("header_unavailable").contains("no such table: sqlite_dbpage"))
		assertNull(ShellFormat.headerFields(ByteArray(99)))
	}

	@Test fun getStatsDoesNotBlameSqliteDbpageForAnInterruptedRead() {
		// CodeRabbit on #2323: any failure was reported as a missing sqlite_dbpage
		engine.answer = { _, _, sql, _ ->
			if (sql.contains("sqlite_dbpage")) {
				throw org.appdevforall.sqlitedebugger.engine
					.DebugEngineException(9, "interrupted")
			}
			QueryResult(emptyList(), emptyList(), 0, false)
		}
		val why = ok("get_stats").getString("header_unavailable")
		assertTrue(why, why.contains("interrupted"))
		assertFalse(why, why.contains("no sqlite_dbpage"))
	}

	@Test fun getStatsCountsTheSchemaInBytes() {
		// CodeRabbit on #2323: length(sql) counts characters, and schema_size is in bytes
		answer("SELECT type, count(*)" to { result(listOf("type", "n", "size"), listOf("table", 1L, 10.0)) })
		ok("get_stats")
		assertTrue(seen.any { it.first.startsWith("SELECT type, count(*), total(length(CAST(sql AS BLOB))) FROM sqlite_master") })
	}

	@Test fun lintSuggestsAnIndexNameThatIsFree() {
		// CodeRabbit on #2323: the shell's name, child_column, can already be taken (here by a table and, in any case,
		// an index), and two keys on the same columns would get the same one
		answer(
			"SELECT s.name, f.id" to {
				result(
					listOf("name", "id", "table", "from", "to"),
					listOf("lines", 0L, "orders", "order_id", "id"),
					listOf("lines", 1L, "archive", "order_id", "id"),
				)
			},
			"SELECT 1 FROM sqlite_master WHERE name = ? COLLATE NOCASE" to { args ->
				val taken = (args[0] as String).lowercase() in setOf("lines_order_id", "lines_order_id_2")
				if (taken) result(listOf("1"), listOf(1L)) else result(listOf("1"))
			},
			"EXPLAIN QUERY PLAN" to { result(listOf("id", "parent", "notused", "detail"), listOf(3L, 0L, 0L, "SCAN lines")) },
		)
		val keys = ok("lint_foreign_keys").getJSONArray("foreign_keys")
		assertEquals("CREATE INDEX \"lines_order_id_3\" ON \"lines\"(\"order_id\");", keys.getJSONObject(0).getString("create_index"))
		assertEquals("CREATE INDEX \"lines_order_id_4\" ON \"lines\"(\"order_id\");", keys.getJSONObject(1).getString("create_index"))
	}

	@Test fun dumpFindsATableWhateverTheCaseOfItsName() {
		// CodeRabbit on #2323: table "orders" missed Orders. The stored name is used after, and a trigger's tbl_name, which
		// is the name as CREATE TRIGGER wrote it, is matched without case too.
		engine.answer = { _, _, sql, args ->
			seen += sql to args
			when {
				sql.startsWith("SELECT name, sql FROM sqlite_master") -> {
					assertTrue(sql, sql.contains("name COLLATE NOCASE IN (?)"))
					val rows = listOf(listOf<Any?>("Orders", "CREATE TABLE Orders(a)"))
					val found = rows.filter { r -> args.any { (it as String).equals(r[0] as String, true) } }
					result(listOf("name", "sql"), *found.toTypedArray())
				}

				sql.startsWith("SELECT sql FROM sqlite_master") -> {
					result(listOf("sql"), listOf("CREATE TRIGGER tr AFTER INSERT ON orders BEGIN SELECT 1; END"))
				}

				sql.startsWith("SELECT name, hidden FROM pragma_table_xinfo") -> {
					result(listOf("name", "hidden"), listOf("a", 0L))
				}

				else -> {
					QueryResult(emptyList(), emptyList(), 0, false)
				}
			}
		}
		val sql = ok("dump", JSONObject().put("table", "orders")).getJSONArray("sql").strings()
		assertEquals("CREATE TABLE Orders(a);", sql[2])
		assertEquals("CREATE TRIGGER tr AFTER INSERT ON orders BEGIN SELECT 1; END;", sql[3])
		val others = seen.single { it.first.startsWith("SELECT sql FROM sqlite_master") }
		assertTrue(others.first, others.first.contains("tbl_name COLLATE NOCASE IN (?)"))
		assertEquals(listOf<Any?>("Orders"), others.second)
		assertEquals(listOf<Any?>("Orders"), seen.single { it.first.startsWith("SELECT name, hidden FROM pragma_table_xinfo") }.second)
	}

	@Test fun dumpRefusesAVirtualTableWhoseShadowTablesAreCut() {
		// CodeRabbit on #2323: a cut list of shadow tables, or of their CREATE statements, made a dump that restores a broken
		// virtual table. The fake engine says hasMore past the row limit (1000) or the byte budget (4 MiB).
		var shadows = 1001
		var bigCreate = false
		engine.answer = { _, _, sql, args ->
			when {
				sql.startsWith("SELECT name, sql FROM sqlite_master") -> {
					val extra =
						when {
							args.size == 1 -> emptyList()
							bigCreate -> listOf(listOf("docs_0", "CREATE TABLE docs_0(a /* ${"x".repeat(5 shl 20)} */)"))
							else -> List(shadows) { listOf("docs_$it", "CREATE TABLE docs_$it(a)") }
						}
					result(listOf("name", "sql"), listOf("docs", "CREATE VIRTUAL TABLE docs USING fts5(body)"), *extra.toTypedArray())
				}

				sql.startsWith("SELECT name FROM pragma_table_list") -> {
					result(listOf("name"), *List(shadows) { listOf("docs_$it") }.toTypedArray())
				}

				else -> {
					QueryResult(emptyList(), emptyList(), 0, false)
				}
			}
		}
		assertTrue(error("dump", JSONObject().put("table", "docs")).contains("more than 1000 shadow tables"))
		// 1000 shadow tables and the virtual table are 1001 rows: the row limit, not the byte budget
		shadows = 1000
		val rows = error("dump", JSONObject().put("table", "docs"))
		assertTrue(rows, rows.contains("its shadow tables are more than 1000 tables"))
		shadows = 1
		bigCreate = true
		val bytes = error("dump", JSONObject().put("table", "docs"))
		assertTrue(bytes, bytes.contains("and its shadow tables come to more than 4 MiB"))
	}

	@Test fun dumpOfAUtf16DatabaseCutsTextAtANulAsTheShellDoes() {
		// review of #2323, R2: hex() gives UTF-16 bytes there, which a CAST in a UTF-8 database would garble.
		// Such TEXT is cut at the NUL by quote(), as the shell does, and the statement is listed as cut (CodeRabbit on
		// #2323, the T7 thread).
		dumpSchema(
			tables = listOf(listOf("t", "CREATE TABLE t(a)")),
			encoding = "UTF-16le",
			rows = { _, _ -> listOf("INSERT INTO \"t\" VALUES('x');", "INSERT INTO \"t\" VALUES('a');") },
			nulCut = setOf("INSERT INTO \"t\" VALUES('a');"),
		)
		val r = ok("dump")
		val select = seen.first { it.first.startsWith("SELECT 'INSERT INTO ") }.first
		assertEquals(
			"SELECT 'INSERT INTO \"t\" VALUES(' || quote(\"a\") || ');', (typeof(\"a\") = 'text' AND instr(\"a\", char(0)) > 0)" +
				", _rowid_ FROM \"t\" ORDER BY _rowid_",
			select,
		)
		assertEquals("INSERT INTO \"t\" VALUES('a');", r.getJSONArray("sql").getString(4))
		val cut = r.getJSONArray("truncated_statements")
		assertEquals(listOf(4), (0 until cut.length()).map { cut.getInt(it) })
	}

	@Test fun dumpRefusesACutColumnName() {
		// CodeRabbit on #2323: a column name cut at the value limit was quoted as another identifier
		engine.answer = { _, _, sql, _ ->
			when {
				sql.startsWith("SELECT name, sql FROM sqlite_master") -> {
					result(listOf("name", "sql"), listOf("t", "CREATE TABLE t(...)"))
				}

				sql.startsWith("SELECT name, hidden FROM pragma_table_xinfo") -> {
					QueryResult(listOf("name", "hidden"), listOf(listOf("a", 0L), listOf("b".repeat(4096), 0L)), 1, false, setOf(2L))
				}

				else -> {
					QueryResult(emptyList(), emptyList(), 0, false)
				}
			}
		}
		val message = error("dump", JSONObject())
		assertTrue(message, message.contains("column name longer than 4096 bytes"))
	}

	@Test fun dumpWritesTextWithANulAsItsBytes() {
		// CodeRabbit on #2323: quote() cuts TEXT at a NUL. Checked against SQLite: the CASE gives
		// CAST(X'610062' AS TEXT) for 'a' || char(0) || 'b', which reads back as the same 3 bytes.
		dumpSchema(tables = listOf(listOf("t", "CREATE TABLE t(a)")))
		ok("dump")
		val select = seen.first { it.first.startsWith("SELECT 'INSERT INTO ") }.first
		assertEquals(
			"SELECT 'INSERT INTO \"t\" VALUES(' || CASE WHEN typeof(\"a\") = 'text' AND instr(\"a\", char(0)) " +
				"THEN 'CAST(X''' || hex(\"a\") || ''' AS TEXT)' ELSE quote(\"a\") END || ');', _rowid_ FROM \"t\" ORDER BY _rowid_",
			select,
		)
	}

	@Test fun lintRefusesACutIdentifier() {
		// CodeRabbit on #2323: a column name cut at the value limit was checked, and suggested, as another column
		val long = "c".repeat(4096)
		answer(
			"SELECT s.name, f.id" to {
				val row = listOf<Any?>("lines", 0L, "orders", long, "id")
				QueryResult(listOf("name", "id", "table", "from", "to"), listOf(row), 1, false, setOf(3L))
			},
		)
		val message = error("lint_foreign_keys", JSONObject())
		assertTrue(message, message.contains("Table \"lines\" has a foreign key that names a table or column longer than 4096 bytes"))
		// and the parent's primary key column, read when the key names none
		answer(
			"SELECT s.name, f.id" to {
				result(listOf("name", "id", "table", "from", "to"), listOf("lines", 0L, "orders", "order_id", null))
			},
			"SELECT name FROM pragma_table_info" to { QueryResult(listOf("name"), listOf(listOf(long)), 1, false, setOf(0L)) },
		)
		val pk = error("lint_foreign_keys", JSONObject())
		assertTrue(pk, pk.contains("Table \"orders\" has a primary key column name longer than 4096 bytes"))
	}

	@Test fun dumpRefusesACutTableOrShadowTableName() {
		// CodeRabbit on #2323: names cut at a value limit were used as other tables
		var cutShadow = false
		val longName = "docs_" + "d".repeat(4095)
		engine.answer = { _, _, sql, args ->
			when {
				sql.startsWith("SELECT name, sql FROM sqlite_master") && args.isEmpty() -> {
					QueryResult(listOf("name", "sql"), listOf(listOf("t", "CREATE TABLE t(a)")), 1, false, setOf(0L))
				}

				sql.startsWith("SELECT name, sql FROM sqlite_master") -> {
					result(listOf("name", "sql"), listOf("docs", "CREATE VIRTUAL TABLE docs USING fts5(body)"))
				}

				sql.startsWith("SELECT name FROM pragma_table_list") && cutShadow -> {
					QueryResult(listOf("name"), listOf(listOf("docs_" + "d".repeat(5 shl 20))), 1, false, setOf(0L))
				}

				sql.startsWith("SELECT name FROM pragma_table_list") -> {
					result(listOf("name"), listOf(longName))
				}

				else -> {
					QueryResult(emptyList(), emptyList(), 0, false)
				}
			}
		}
		// a 4,100-byte shadow table name is read whole, with the same limit as a table's name (review of #2323, R5)
		ok("dump", JSONObject().put("table", "docs"))
		val shadowQuery = engine.queries.single { it.first.startsWith("SELECT name FROM pragma_table_list") }
		assertTrue(shadowQuery.second.toString(), shadowQuery.second.maxTextBytes >= longName.length)
		val table = error("dump", JSONObject())
		assertTrue(table, table.contains("a table name longer than 4 MiB"))
		cutShadow = true
		val shadow = error("dump", JSONObject().put("table", "docs"))
		assertTrue(shadow, shadow.contains("Virtual table \"docs\" has a shadow table name longer than 4 MiB"))
	}
}
