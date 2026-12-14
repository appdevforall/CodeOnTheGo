package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.engine.AppConnection
import org.appdevforall.sqlitedebugger.engine.DebugEngineException
import org.appdevforall.sqlitedebugger.engine.FakeDebugEngine
import org.appdevforall.sqlitedebugger.engine.QueryResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** An engine answer: path, writable, SQL, args. */
private typealias Answer = (String, Boolean, String, List<Any?>) -> QueryResult

/**
 * get_template_variables (ADFA-7302). The engine's answers are the rows SQLite 3.53 gave for the same SQL on this
 * schema (a Room-like database with an FTS4 table kept in step by Room's triggers):
 *
 * ```
 * CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT);
 * CREATE TABLE p(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL DEFAULT 'x', g INT GENERATED ALWAYS AS (id*2));
 * CREATE TABLE c(a INT, b INT, pid INT REFERENCES p(id) ON DELETE CASCADE, PRIMARY KEY(a,b)) WITHOUT ROWID;
 * CREATE INDEX ci ON c(pid, a+1);
 * CREATE UNIQUE INDEX pn ON p(name) WHERE name<>'';
 * CREATE VIRTUAL TABLE f USING fts4(content='p', name);
 * CREATE TRIGGER room_fts_content_sync_f_BEFORE_UPDATE BEFORE UPDATE ON p BEGIN DELETE FROM f WHERE docid=OLD.rowid; END;
 * CREATE VIEW v AS SELECT * FROM p;
 * ```
 */
class TemplateVariablesTest {
	private val engine =
		FakeDebugEngine().also {
			it.appConnections += AppConnection(1, "/data/app.db", false, false, 1, 5)
			it.appConnections += AppConnection(2, "/data/androidx.work.workdb", false, false, 1, 5)
		}
	private var environment: JSONObject? = null
	private var now = 1_000_000L
	private val tools = DatabaseTools(engine, null, { now }, environment = { environment })

	private fun call(args: JSONObject): JSONObject {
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
				.put("params", JSONObject().put("name", "get_template_variables").put("arguments", args))
		val r = JSONObject(protocol.post(request.toString(), session, null).body!!).getJSONObject("result")
		assertFalse(r.toString(), r.getBoolean("isError"))
		return r.getJSONObject("structuredContent")
	}

	private fun rows(
		vararg rows: List<Any?>,
		columns: Int = rows.firstOrNull()?.size ?: 1,
	) = QueryResult(List(columns) { "c$it" }, rows.toList(), 0, false)

	private val roomSchema: (String, Boolean, String, List<Any?>) -> QueryResult = { path, _, sql, _ ->
		when {
			path != "/data/app.db" -> {
				if (sql.startsWith("PRAGMA")) rows(listOf(0L)) else rows()
			}

			sql == "PRAGMA user_version" -> {
				rows(listOf(3L))
			}

			sql == "PRAGMA journal_mode" -> {
				rows(listOf("wal"))
			}

			sql == "PRAGMA page_size" -> {
				rows(listOf(4096L))
			}

			sql == "PRAGMA page_count" -> {
				rows(listOf(12L))
			}

			sql.startsWith("SELECT name, type, wr FROM pragma_table_list") -> {
				rows(
					listOf("c", "table", 1L),
					listOf("f", "virtual", 0L),
					listOf("f_docsize", "shadow", 0L),
					listOf("p", "table", 0L),
					listOf("room_master_table", "table", 0L),
					listOf("sqlite_schema", "table", 0L),
					listOf("sqlite_sequence", "table", 0L),
				)
			}

			sql.startsWith("SELECT t.name, c.name") -> {
				rows(
					listOf("c", "a", "INT", 1L, null, 1L, 0L),
					listOf("c", "b", "INT", 1L, null, 2L, 0L),
					listOf("c", "pid", "INT", 0L, null, 0L, 0L),
					listOf("f", "name", "", 0L, null, 0L, 0L),
					listOf("f", "f", "", 0L, null, 0L, 1L),
					listOf("f", "docid", "", 0L, null, 0L, 1L),
					listOf("f_docsize", "docid", "INTEGER", 0L, null, 1L, 0L),
					listOf("f_docsize", "size", "BLOB", 0L, null, 0L, 0L),
					listOf("p", "id", "INTEGER", 0L, null, 1L, 0L),
					listOf("p", "name", "TEXT", 1L, "'x'", 0L, 0L),
					listOf("p", "g", "INT", 0L, null, 0L, 2L),
					listOf("room_master_table", "id", "INTEGER", 0L, null, 1L, 0L),
					listOf("room_master_table", "identity_hash", "TEXT", 0L, null, 0L, 0L),
					listOf("sqlite_sequence", "name", "", 0L, null, 0L, 0L),
				)
			}

			sql.startsWith("SELECT t.name, il.name") -> {
				rows(
					listOf("c", "ci", 0L, "c", 0L, "pid"),
					listOf("c", "ci", 0L, "c", 0L, null),
					listOf("c", "sqlite_autoindex_c_1", 1L, "pk", 0L, "a"),
					listOf("c", "sqlite_autoindex_c_1", 1L, "pk", 0L, "b"),
					listOf("p", "pn", 1L, "c", 1L, "name"),
				)
			}

			sql.startsWith("SELECT t.name, f.id") -> {
				rows(listOf("c", 0L, "p", "pid", "id", "NO ACTION", "CASCADE"))
			}

			sql.startsWith("SELECT type, name, tbl_name") -> {
				rows(
					listOf("table", "f", "f", "CREATE VIRTUAL TABLE f USING fts4(content='p', name)"),
					listOf("trigger", "room_fts_content_sync_f_BEFORE_UPDATE", "p", null),
					listOf("view", "v", "v", null),
				)
			}

			sql.startsWith("SELECT identity_hash FROM room_master_table") -> {
				rows(listOf("abc123"))
			}

			else -> {
				rows()
			}
		}
	}

	private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

	private fun JSONArray.values() = (0 until length()).map { get(it) }

	@Test fun readsEveryListOfARoomDatabase() {
		engine.answer = roomSchema
		val db = call(JSONObject().put("database", "/data/app.db")).getJSONArray("databases").getJSONObject(0)
		assertEquals("app.db", db.getString("name"))
		assertTrue(db.isNull("library"))
		assertEquals(3, db.getInt("user_version"))
		assertEquals("wal", db.getString("journal_mode"))
		assertEquals(4096, db.getInt("page_size"))
		assertEquals(12, db.getInt("page_count"))

		val tables = db.getJSONArray("tables").objects().associateBy { it.getString("name") }
		// sqlite_ tables are left out; the shadow table is listed with its type.
		assertEquals(listOf("c", "f", "f_docsize", "p", "room_master_table"), tables.keys.toList())
		assertEquals("shadow", tables.getValue("f_docsize").getString("type"))

		val c = tables.getValue("c")
		assertTrue(c.getBoolean("without_rowid"))
		assertEquals(listOf("a", "b"), c.getJSONArray("primary_key").values())
		val ci = c.getJSONArray("indexes").objects().first { it.getString("name") == "ci" }
		// An expression in an index is a null column.
		assertEquals(listOf("pid", JSONObject.NULL), ci.getJSONArray("columns").values())
		assertEquals(
			"pk",
			c
				.getJSONArray("indexes")
				.objects()
				.first { it.getString("name") == "sqlite_autoindex_c_1" }
				.getString("origin"),
		)
		val fk = c.getJSONArray("foreign_keys").getJSONObject(0)
		assertEquals("p", fk.getString("table"))
		assertEquals(listOf("pid"), fk.getJSONArray("from").values())
		assertEquals("CASCADE", fk.getString("on_delete"))

		// A virtual table's hidden columns are left out; a generated column is kept and marked.
		assertEquals(1, tables.getValue("f").getInt("column_count"))
		val p = tables.getValue("p")
		assertEquals(3, p.getInt("column_count"))
		val name = p.getJSONArray("columns").getJSONObject(1)
		assertEquals("TEXT", name.getString("declared_type"))
		assertTrue(name.getBoolean("not_null"))
		assertEquals("'x'", name.getString("default"))
		assertTrue(p.getJSONArray("columns").getJSONObject(2).getBoolean("generated"))
		assertTrue(p.getJSONArray("indexes").getJSONObject(0).getBoolean("partial"))

		assertEquals(listOf("f"), db.getJSONArray("fts_tables").values())
		assertEquals("v", db.getJSONArray("views").getJSONObject(0).getString("name"))
		assertEquals("p", db.getJSONArray("triggers").getJSONObject(0).getString("table"))
		assertTrue(db.getBoolean("has_sqlite_sequence"))

		val room = db.getJSONObject("room")
		assertEquals(3, room.getInt("schema_version"))
		assertEquals("abc123", room.getString("identity_hash"))
		assertEquals(listOf("room_master_table"), room.getJSONArray("own_tables").values())
		assertEquals(listOf("room_fts_content_sync_f_BEFORE_UPDATE"), room.getJSONArray("fts_sync_triggers").values())
	}

	@Test fun aDatabaseWithoutRoomMasterTableHasNoRoomAndALibraryIsNamed() {
		engine.answer = roomSchema
		val out = call(JSONObject())
		val byName = out.getJSONArray("databases").objects().associateBy { it.getString("name") }
		assertEquals(setOf("app.db", "androidx.work.workdb"), byName.keys)
		val work = byName.getValue("androidx.work.workdb")
		assertEquals("androidx.work", work.getString("library"))
		assertTrue(work.isNull("room"))
		assertFalse(work.getBoolean("has_sqlite_sequence"))
		assertEquals(0, out.getJSONArray("errors").length())
		// Only the identity hash read touches a table's rows, and only for Room's own table.
		assertTrue(engine.queries.none { it.first.contains("count(", ignoreCase = true) })
	}

	@Test fun appAndDeviceComeFromTheEnvironmentAndAreNullWithoutOne() {
		engine.answer = roomSchema
		assertTrue(call(JSONObject()).isNull("app"))
		environment =
			JSONObject()
				.put("app", JSONObject().put("package", "com.example"))
				.put("device", JSONObject().put("api_level", 34))
		val out = call(JSONObject())
		assertEquals("com.example", out.getJSONObject("app").getString("package"))
		assertEquals(34, out.getJSONObject("device").getInt("api_level"))
	}

	@Test fun aDatabaseThatFailsIsAnErrorAndTheOthersStillCome() {
		engine.answer = { path, w, sql, a ->
			if (path == "/data/androidx.work.workdb" && sql.startsWith("SELECT name, type")) {
				throw DebugEngineException(11, "database disk image is malformed")
			}
			roomSchema(path, w, sql, a)
		}
		val out = call(JSONObject())
		assertEquals(1, out.getJSONArray("databases").length())
		val error = out.getJSONArray("errors").getJSONObject(0)
		assertEquals("/data/androidx.work.workdb", error.getString("database"))
		assertTrue(error.getString("error"), error.getString("error").contains("malformed"))
	}

	// F04: a virtual table whose module the server connection lacks fails pragma_table_xinfo ("no such module").
	@Test fun aTableThatCannotBeReadLosesOnlyItsOwnListsAndSaysWhy() {
		engine.answer = { path, w, sql, a ->
			val bulk = sql.startsWith("SELECT t.name, c.name") && !sql.contains("AND t.name = ")
			val forBad = sql.startsWith("SELECT t.name, c.name") && sql.contains("AND t.name = 'f'")
			if (path == "/data/app.db" && (bulk || forBad)) throw DebugEngineException(1, "no such module: fts4")
			if (path == "/data/app.db" && sql.startsWith("SELECT t.name, c.name")) {
				val table = Regex("AND t.name = '([^']*)'").find(sql)!!.groupValues[1]
				QueryResult(
					List(7) { "c$it" },
					roomSchema(path, w, "SELECT t.name, c.name", a).rows.filter { it[0] == table },
					0,
					false,
				)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(0, out.getJSONArray("errors").length())
		val tables =
			out
				.getJSONArray("databases")
				.getJSONObject(0)
				.getJSONArray("tables")
				.objects()
				.associateBy { it.getString("name") }
		val bad = tables.getValue("f")
		assertEquals(0, bad.getJSONArray("columns").length())
		assertTrue(bad.getString("error"), bad.getString("error").contains("no such module"))
		val good = tables.getValue("p")
		assertTrue(good.isNull("error"))
		assertEquals(listOf("id", "name", "g"), good.getJSONArray("columns").objects().map { it.getString("name") })
		assertEquals(
			listOf("a", "b", "pid"),
			tables
				.getValue("c")
				.getJSONArray("columns")
				.objects()
				.map { it.getString("name") },
		)
	}

	private fun failColumnsWith(error: DebugEngineException) {
		engine.answer = { path, w, sql, a ->
			if (path == "/data/app.db" && sql.startsWith("SELECT t.name, c.name")) throw error
			roomSchema(path, w, sql, a)
		}
	}

	// F08: only the per-table kind of failure falls back to reading each table alone.
	@Test fun aFailureNoSingleTableCausedPutsTheDatabaseInErrors() {
		for (error in listOf(
			DebugEngineException(14, "unable to open database file"),
			DebugEngineException(11, "database disk image is malformed"),
			DebugEngineException(1, "near \"FROM\": syntax error"),
		)) {
			failColumnsWith(error)
			engine.queries.clear()
			val out = call(JSONObject().put("database", "/data/app.db"))
			assertEquals(0, out.getJSONArray("databases").length())
			val e = out.getJSONArray("errors").getJSONObject(0)
			assertEquals("/data/app.db", e.getString("database"))
			assertTrue(e.getString("error"), e.getString("error").contains(error.message!!))
			// No table-by-table read was tried: the one columns query, with no table filter.
			val columnQueries = engine.queries.map { it.first }.filter { it.startsWith("SELECT t.name, c.name") }
			assertEquals(error.message, 1, columnQueries.size)
			assertFalse(columnQueries.single(), columnQueries.single().contains("AND t.name = "))
		}
	}

	@Test fun everyTableFailingPutsTheDatabaseInErrorsNotSuccess() {
		failColumnsWith(DebugEngineException(1, "no such module: fts4"))
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(0, out.getJSONArray("databases").length())
		assertTrue(
			out
				.getJSONArray("errors")
				.getJSONObject(0)
				.getString("error")
				.contains("no such module"),
		)
	}

	// F3/F4: in the one-table-at-a-time read a database-wide error is the database's, not that table's.
	@Test fun aLockOnOneTableInTheFallbackPutsTheDatabaseInErrors() {
		engine.answer = { path, w, sql, a ->
			val q = sql.startsWith("SELECT t.name, c.name") && path == "/data/app.db"
			when {
				q && !sql.contains("AND t.name = ") -> throw DebugEngineException(1, "no such module: fts4")
				q && sql.contains("AND t.name = 'f'") -> throw DebugEngineException(1, "no such module: fts4")
				q && sql.contains("AND t.name = 'p'") -> throw DebugEngineException(5, "database is locked")
				q -> QueryResult(List(7) { "c$it" }, emptyList(), 0, false)
				else -> roomSchema(path, w, sql, a)
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(0, out.getJSONArray("databases").length())
		assertTrue(
			out
				.getJSONArray("errors")
				.getJSONObject(0)
				.getString("error")
				.contains("database is locked"),
		)
	}

	// F5: the row cap is for the whole list, not each table read alone.
	@Test fun theRowCapCountsAllTablesTogetherInTheFallback() {
		engine.answer = { path, w, sql, a ->
			val q = sql.startsWith("SELECT t.name, c.name") && path == "/data/app.db"
			if (q && !sql.contains("AND t.name = ")) throw DebugEngineException(1, "no such module: fts4")
			if (q) {
				val table = Regex("AND t.name = '([^']*)'").find(sql)!!.groupValues[1]
				val n = if (table == "c" || table == "p") 12_000 else 0
				QueryResult(List(7) { "c$it" }, List(n) { listOf(table, "col$it", "INT", 0L, null, 0L, 0L) }, 0, false)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		val db = out.getJSONArray("databases").getJSONObject(0)
		val columns = db.getJSONArray("tables").objects().sumOf { it.getJSONArray("columns").length() }
		assertEquals(DatabaseTools.MAX_TEMPLATE_ROWS, columns)
		assertTrue(out.getBoolean("truncated"))
	}

	@Test fun aListPastTheLimitIsCutAndSaysSo() {
		val many = (0..DatabaseTools.MAX_TEMPLATE_ROWS).map { listOf("t%05d".format(it), "table", 0L) }
		engine.answer = { path, w, sql, a ->
			if (sql.startsWith("SELECT name, type, wr")) {
				QueryResult(listOf("name", "type", "wr"), many, 0, false)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertTrue(out.getBoolean("truncated"))
		assertEquals(
			DatabaseTools.MAX_TEMPLATE_ROWS,
			out
				.getJSONArray("databases")
				.getJSONObject(0)
				.getJSONArray("tables")
				.length(),
		)
	}

	@Test fun aListOfExactlyTheLimitIsWhole() {
		val exact = (1..DatabaseTools.MAX_TEMPLATE_ROWS).map { listOf("t%05d".format(it), "table", 0L) }
		engine.answer = { path, w, sql, a ->
			if (sql.startsWith("SELECT name, type, wr")) {
				QueryResult(listOf("name", "type", "wr"), exact, 0, false)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		assertFalse(call(JSONObject().put("database", "/data/app.db")).getBoolean("truncated"))
	}

	@Test fun databasesLeftUnreadWhenTheTimeLimitPassesAreInErrors() {
		// The paths sort as androidx.work.workdb, then app.db: the limit passes while the first is read.
		val read = mutableSetOf<String>()
		engine.answer = { path, w, sql, a ->
			read += path
			if (path == "/data/androidx.work.workdb" && sql.startsWith("PRAGMA user_version")) {
				now += DatabaseTools.DEADLINE_MS + 1
				throw DebugEngineException(9, "interrupted")
			}
			roomSchema(path, w, sql, a)
		}
		val out = call(JSONObject())
		assertEquals(0, out.getJSONArray("databases").length())
		val errors = out.getJSONArray("errors").objects()
		assertEquals(listOf("/data/androidx.work.workdb", "/data/app.db"), errors.map { it.getString("database") })
		assertEquals(DatabaseTools.TIME_LIMIT_SKIP, errors[1].getString("error"))
		assertEquals(setOf("/data/androidx.work.workdb"), read)
	}

	@Test fun anOddAnswerFromOneDatabaseIsItsErrorAndTheOthersStillCome() {
		engine.answer = { path, w, sql, a ->
			if (path == "/data/androidx.work.workdb" && sql.startsWith("SELECT name, type, wr")) {
				rows(listOf(5L, "table", 0L))
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val out = call(JSONObject())
		assertEquals(listOf("app.db"), out.getJSONArray("databases").objects().map { it.getString("name") })
		val error = out.getJSONArray("errors").getJSONObject(0)
		assertEquals("/data/androidx.work.workdb", error.getString("database"))
		assertTrue(error.getString("error"), error.getString("error").startsWith("ClassCastException"))
	}

	@Test fun onlyRoomsOwnTablesAreListedAsRoomsEvenWhenAnAppTableStartsWithRoom() {
		engine.answer = { path, w, sql, a ->
			if (path == "/data/app.db" && sql.startsWith("SELECT name, type, wr")) {
				rows(
					listOf("room_booking", "table", 0L),
					listOf("room_master_table", "table", 0L),
					listOf("room_table_modification_log", "table", 0L),
				)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val room = call(JSONObject().put("database", "/data/app.db")).getJSONArray("databases").getJSONObject(0).getJSONObject("room")
		assertEquals(listOf("room_master_table", "room_table_modification_log"), room.getJSONArray("own_tables").values())
	}

	@Test fun aPageThatIsEmptyButSaysThereIsMoreMarksTheResultTruncated() {
		engine.answer = roomSchema
		engine.rawPage = { _, sql ->
			if (sql.startsWith("SELECT name, type, wr")) QueryResult(listOf("name", "type", "wr"), emptyList(), 0, true) else null
		}
		assertTrue(call(JSONObject().put("database", "/data/app.db")).getBoolean("truncated"))
	}

	/** [answer], with each TEXT value cut at the query's limit and marked, as the native engine does (ASCII here). */
	private fun cutAtTheTextLimit(answer: Answer): Answer =
		{ path, w, sql, a ->
			val all = answer(path, w, sql, a)
			val limit =
				engine.queries
					.last()
					.second.maxTextBytes
			val cut = HashSet<Long>()
			val rows =
				all.rows.mapIndexed { r, row ->
					row.mapIndexed { c, v ->
						if (v is String && v.length > limit) {
							cut += r.toLong() * all.columns.size + c
							v.substring(0, limit)
						} else {
							v
						}
					}
				}
			all.copy(rows = rows, truncatedCells = cut.size, truncatedCellIndexes = cut)
		}

	/** [roomSchema], with p.name's default replaced by [default]. */
	private fun withDefault(default: String): Answer =
		{ path, w, sql, a ->
			val all = roomSchema(path, w, sql, a)
			if (path == "/data/app.db" && sql.startsWith("SELECT t.name, c.name")) {
				all.copy(
					rows = all.rows.map { if (it[0] == "p" && it[1] == "name") it.toMutableList().also { r -> r[4] = default } else it },
				)
			} else {
				all
			}
		}

	private fun pNameDefault(out: JSONObject) =
		out
			.getJSONArray("databases")
			.getJSONObject(0)
			.getJSONArray("tables")
			.objects()
			.first { it.getString("name") == "p" }
			.getJSONArray("columns")
			.objects()
			.first { it.getString("name") == "name" }
			.getString("default")

	@Test fun aDefaultLongerThanQuerysTextLimitComesWhole() {
		val default = "'" + "x".repeat(5000) + "'"
		engine.answer = cutAtTheTextLimit(withDefault(default))
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(default, pNameDefault(out))
		assertFalse(out.getBoolean("truncated"))
	}

	@Test fun aValueCutAtTheTextLimitMarksTheResultTruncated() {
		val default = "'" + "x".repeat(DatabaseTools.MAX_SCHEMA_SQL_BYTES) + "'"
		engine.answer = cutAtTheTextLimit(withDefault(default))
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertTrue(pNameDefault(out).length < default.length)
		assertTrue(out.getBoolean("truncated"))
	}

	@Test fun aCutVirtualTableStatementWhoseModuleIsReadIsNotTruncation() {
		val long =
			"CREATE VIRTUAL TABLE f USING fts4(content='p', name, tokenize=unicode61 \"" +
				"x".repeat(DatabaseTools.MAX_SCHEMA_SQL_BYTES) + "\")"
		engine.answer =
			cutAtTheTextLimit { path, w, sql, a ->
				if (path == "/data/app.db" && sql.startsWith("SELECT type, name, tbl_name")) {
					rows(listOf("table", "f", "f", long))
				} else {
					roomSchema(path, w, sql, a)
				}
			}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(
			listOf("f"),
			out
				.getJSONArray("databases")
				.getJSONObject(0)
				.getJSONArray("fts_tables")
				.values(),
		)
		assertFalse(out.getBoolean("truncated"))
	}

	// T41: a page stops early at its byte budget, so pages need not end on the cap and the last one can cross it.
	@Test fun aLastPageThatCrossesTheLimitIsCutAndSaysSo() {
		engine.answer = roomSchema
		var next = 0
		engine.rawPage = { _, sql ->
			if (sql.startsWith("SELECT name, type, wr")) {
				// 500, then 1000 a page: the 21st page ends at 20,500 rows and says there is no more.
				val size = if (next == 0) 500 else 1000
				val page = List(size) { listOf("t%05d".format(next + it), "table", 0L) }
				next += size
				QueryResult(listOf("name", "type", "wr"), page, 0, next < DatabaseTools.MAX_TEMPLATE_ROWS + 500)
			} else {
				null
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertTrue(out.getBoolean("truncated"))
		assertEquals(
			DatabaseTools.MAX_TEMPLATE_ROWS,
			out
				.getJSONArray("databases")
				.getJSONObject(0)
				.getJSONArray("tables")
				.length(),
		)
	}

	// T40: an app's own room_master_table without Room's columns is an ordinary table, not a failed database.
	@Test fun aRoomMasterTableWithoutRoomsColumnsIsNotRoom() {
		engine.answer = { path, w, sql, a ->
			when {
				path == "/data/app.db" && sql.startsWith("SELECT t.name, c.name") -> {
					QueryResult(
						List(7) { "c$it" },
						roomSchema(path, w, sql, a).rows.filterNot { it[0] == "room_master_table" && it[1] == "identity_hash" },
						0,
						false,
					)
				}

				sql.startsWith("SELECT identity_hash FROM room_master_table") -> {
					throw DebugEngineException(1, "no such column: identity_hash")
				}

				else -> {
					roomSchema(path, w, sql, a)
				}
			}
		}
		val out = call(JSONObject().put("database", "/data/app.db"))
		assertEquals(0, out.getJSONArray("errors").length())
		val db = out.getJSONArray("databases").getJSONObject(0)
		assertTrue(db.isNull("room"))
		assertTrue(
			db
				.getJSONArray("tables")
				.objects()
				.any { it.getString("name") == "room_master_table" },
		)
	}

	// T44: SQLite takes the module name in quotes too.
	@Test fun aQuotedModuleNameIsAnFtsTable() {
		for (module in listOf("\"fts5\"", "'fts4'", "`fts3`", "[fts5]", "FTS5")) {
			engine.answer = { path, w, sql, a ->
				if (path == "/data/app.db" && sql.startsWith("SELECT type, name, tbl_name")) {
					rows(listOf("table", "f", "f", "CREATE VIRTUAL TABLE f USING $module(name)"))
				} else {
					roomSchema(path, w, sql, a)
				}
			}
			val db = call(JSONObject().put("database", "/data/app.db")).getJSONArray("databases").getJSONObject(0)
			assertEquals(module, listOf("f"), db.getJSONArray("fts_tables").values())
		}
	}

	// T39: a shadow table's indexes (FTS5's _idx and _config have primary-key ones) are listed as a table's are.
	@Test fun aShadowTablesIndexesAreListed() {
		engine.answer = { path, w, sql, a ->
			if (path == "/data/app.db" && sql.startsWith("SELECT t.name, il.name")) {
				// SQLite's answer to the type filter: the shadow table's index comes only when the query asks for shadow tables.
				val shadow = sql.contains("'shadow'")
				QueryResult(
					List(6) { "c$it" },
					roomSchema(path, w, sql, a).rows +
						(if (shadow) listOf(listOf("f_docsize", "sqlite_autoindex_f_docsize_1", 1L, "pk", 0L, "docid")) else emptyList()),
					0,
					false,
				)
			} else {
				roomSchema(path, w, sql, a)
			}
		}
		val tables =
			call(JSONObject().put("database", "/data/app.db"))
				.getJSONArray("databases")
				.getJSONObject(0)
				.getJSONArray("tables")
				.objects()
				.associateBy { it.getString("name") }
		assertEquals(
			listOf("sqlite_autoindex_f_docsize_1"),
			tables
				.getValue("f_docsize")
				.getJSONArray("indexes")
				.objects()
				.map { it.getString("name") },
		)
	}

	// U16: the module is read after the table name, so a quoted name holding USING is not taken for it.
	@Test fun aTableNameHoldingUsingIsNotReadAsTheModule() {
		for (create in listOf(
			"CREATE VIRTUAL TABLE \"USING other\" USING fts5(name)",
			"CREATE VIRTUAL TABLE [x using y] USING fts4(name)",
			"CREATE VIRTUAL TABLE main.'USING z' USING \"fts5\"(name)",
		)) {
			engine.answer = { path, w, sql, a ->
				if (path == "/data/app.db" && sql.startsWith("SELECT type, name, tbl_name")) {
					rows(listOf("table", "f", "f", create))
				} else {
					roomSchema(path, w, sql, a)
				}
			}
			val db = call(JSONObject().put("database", "/data/app.db")).getJSONArray("databases").getJSONObject(0)
			assertEquals(create, listOf("f"), db.getJSONArray("fts_tables").values())
		}
	}

	// F1083: the module is found as SQLite's tokenizer finds it: non-ASCII and $ in a bare name, comments between parts.
	@Test fun aModuleIsFoundAfterANonAsciiNameOrAComment() {
		val missed =
			listOf(
				"CREATE VIRTUAL TABLE índice USING fts5(a)",
				"CREATE VIRTUAL TABLE t\$x USING fts5(a)",
				"CREATE VIRTUAL TABLE t /*x*/ USING fts5(a)",
				"CREATE VIRTUAL TABLE t -- x\n USING fts4(a)",
				"CREATE VIRTUAL TABLE main/* a */./* b */\"x\"USING/*c*/fts3(a)",
			).filter { create ->
				engine.answer = { path, w, sql, a ->
					if (path == "/data/app.db" && sql.startsWith("SELECT type, name, tbl_name")) {
						rows(listOf("table", "f", "f", create))
					} else {
						roomSchema(path, w, sql, a)
					}
				}
				val db = call(JSONObject().put("database", "/data/app.db")).getJSONArray("databases").getJSONObject(0)
				db.getJSONArray("fts_tables").values() != listOf("f")
			}
		assertEquals(emptyList<String>(), missed)
	}
}
