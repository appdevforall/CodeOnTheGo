package org.appdevforall.sqlitedebugger.mcp

import org.appdevforall.sqlitedebugger.engine.AppConnection
import org.appdevforall.sqlitedebugger.engine.DebugEngine
import org.appdevforall.sqlitedebugger.engine.DebugEngineException
import org.appdevforall.sqlitedebugger.engine.Event
import org.appdevforall.sqlitedebugger.engine.EventDecoder
import org.appdevforall.sqlitedebugger.engine.EventKind
import org.appdevforall.sqlitedebugger.engine.ExecuteResult
import org.appdevforall.sqlitedebugger.engine.FakeDebugEngine
import org.appdevforall.sqlitedebugger.engine.QueryLimits
import org.appdevforall.sqlitedebugger.engine.QueryResult
import org.appdevforall.sqlitedebugger.engine.RowValues
import org.appdevforall.sqlitedebugger.engine.ServerConnection
import org.appdevforall.sqlitedebugger.engine.StatementCounters
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DatabaseToolsTest {
	private val engine = FakeDebugEngine()
	private var now = 1_000_000L
	private var dir: File? = null
	private val tools get() = DatabaseTools(engine, dir, { now })
	private val seenSql = mutableListOf<String>()

	private fun conn(
		id: Long,
		path: String,
		closing: Boolean = false,
	) = AppConnection(id, path, false, closing, 1_700_000_000_000_000_000L + id, 5)

	private fun runTool(
		t: DatabaseTools,
		name: String,
		args: JSONObject = JSONObject(),
	): JSONObject {
		val protocol = McpProtocol(t.tools(), "test", { "s" }, 4)
		val init =
			JSONObject()
				.put("jsonrpc", "2.0")
				.put("id", 1)
				.put("method", "initialize")
				.put("params", JSONObject().put("protocolVersion", "2025-06-18"))
				.toString()
		val session = protocol.post(init, null, null).headers[McpProtocol.SESSION_HEADER]!!
		val call =
			JSONObject()
				.put("jsonrpc", "2.0")
				.put("id", 2)
				.put("method", "tools/call")
				.put("params", JSONObject().put("name", name).put("arguments", args))
				.toString()
		return JSONObject(protocol.post(call, session, null).body!!).getJSONObject("result")
	}

	private fun ok(
		name: String,
		args: JSONObject = JSONObject(),
		t: DatabaseTools = tools,
	): JSONObject {
		val r = runTool(t, name, args)
		assertFalse(r.toString(), r.getBoolean("isError"))
		return r.getJSONObject("structuredContent")
	}

	private fun db(path: String = "/data/a.db") = JSONObject().put("database", path)

	private fun answerWith(vararg byPrefix: Pair<String, QueryResult>) {
		engine.answer = { _, _, sql, _ ->
			seenSql += sql
			byPrefix.firstOrNull { sql.startsWith(it.first) }?.second ?: QueryResult(emptyList(), emptyList(), 0, false)
		}
	}

	@Test fun everyToolButExecuteIsReadOnly() {
		val list = tools.tools()
		assertEquals(
			listOf(
				"list_databases",
				"list_connections",
				"get_schema",
				"query",
				"execute",
				"explain_query_plan",
				"get_stats",
				"integrity_check",
				"suggest_indexes",
				"get_template_variables",
				"lint_foreign_keys",
				"dump",
				"export",
				"get_events",
			),
			list.map { it.name },
		)
		for (tool in list) {
			val annotations = tool.describe().getJSONObject("annotations")
			assertEquals(tool.name, tool.name != "execute", annotations.getBoolean("readOnlyHint"))
			assertEquals(tool.name, tool.name == "execute", annotations.getBoolean("destructiveHint"))
		}
	}

	@Test fun everyToolThatRunsAStatementSaysAStatementOnANonWalDatabaseStopsAfterOneAndAHalfSeconds() {
		val list = tools.tools().associateBy { it.name }
		listOf(
			"get_schema",
			"query",
			"explain_query_plan",
			"get_stats",
			"integrity_check",
			"lint_foreign_keys",
			"dump",
			"export",
		).forEach { name ->
			val d = list.getValue(name).describe().getString("description")
			assertTrue("$name: $d", d.contains("not in WAL mode a statement is stopped after 1.5 s"))
			assertTrue("$name: $d", d.contains("WAL mode has no such limit"))
		}
		assertTrue(
			list
				.getValue("integrity_check")
				.describe()
				.getString("description")
				.contains("will stop early"),
		)
		// the text has to say what the C constant is (the unit tests run in the module's folder)
		assertTrue(File("src/main/cpp/sqlitedbg.h").readText().contains("#define SQLITEDBG_SERVER_NON_WAL_MS 1500\n"))
	}

	@Test fun listDatabasesGroupsByPathAndSkipsEmpty() {
		engine.appConnections += listOf(conn(1, "/data/a.db"), conn(2, "/data/a.db"), conn(3, ""), conn(4, "/data/b.db"))
		val dbs = ok("list_databases").getJSONArray("databases")
		assertEquals(2, dbs.length())
		assertEquals("/data/a.db", dbs.getJSONObject(0).getString("path"))
		assertEquals(2, dbs.getJSONObject(0).getInt("connections"))
		assertTrue(dbs.getJSONObject(1).getBoolean("available"))
	}

	@Test fun listDatabasesCallsAPathAvailableOnlyWhileAnAppConnectionIsNotClosing() {
		engine.appConnections +=
			listOf(
				conn(1, "/data/a.db", closing = true),
				conn(2, "/data/a.db", closing = true),
				conn(3, "/data/b.db", closing = true),
				conn(4, "/data/b.db"),
			)
		val dbs = ok("list_databases").getJSONArray("databases")
		assertEquals(2, dbs.length())
		assertEquals("/data/a.db", dbs.getJSONObject(0).getString("path"))
		assertFalse("every connection to a.db is closing", dbs.getJSONObject(0).getBoolean("available"))
		assertEquals(2, dbs.getJSONObject(0).getInt("connections"))
		assertTrue("b.db has one connection that is not closing", dbs.getJSONObject(1).getBoolean("available"))
	}

	@Test fun theUnknownDatabaseErrorListsNoPathWhoseConnectionsAreAllClosing() {
		engine.appConnections += listOf(conn(1, "/data/a.db", closing = true), conn(2, "/data/b.db"))
		val r = runTool(tools, "query", db("/data/a.db").put("sql", "select 1"))
		assertTrue(r.toString(), r.getBoolean("isError"))
		assertEquals(
			listOf("/data/b.db"),
			r.getJSONObject("structuredContent").getJSONArray("available").let { a ->
				(0 until a.length()).map { a.getString(it) }
			},
		)
		assertTrue(engine.openedServerConnections.isEmpty())
		assertEquals(0, engine.openAttempts)
	}

	@Test fun listDatabasesAddsUnopenedFilesButNotSideFiles() {
		val d =
			kotlin.io.path
				.createTempDirectory("dbs")
				.toFile()
		try {
			listOf("open.db", "closed.db", "closed.db-wal", "closed.db-shm", "closed.db-journal").forEach { File(d, it).writeText("x") }
			dir = d
			engine.appConnections += conn(1, File(d, "open.db").absolutePath)
			val dbs = ok("list_databases").getJSONArray("databases")
			assertEquals(2, dbs.length())
			assertTrue(dbs.getJSONObject(0).getBoolean("available"))
			val closed = dbs.getJSONObject(1)
			assertEquals(File(d, "closed.db").absolutePath, closed.getString("path"))
			assertFalse(closed.getBoolean("available"))
		} finally {
			d.deleteRecursively()
		}
	}

	@Test fun listDatabasesMatchesOpenFilesThroughASymlinkedFolder() {
		val root =
			kotlin.io.path
				.createTempDirectory("dbs")
		try {
			val real =
				java.nio.file.Files
					.createDirectory(root.resolve("real"))
					.toFile()
			val link = root.resolve("link")
			java.nio.file.Files
				.createSymbolicLink(link, real.toPath())
			listOf("open.db", "closed.db").forEach { File(real, it).writeText("x") }
			// the folder is listed through the link, the connection reports the real path
			dir = link.toFile()
			engine.appConnections += conn(1, File(real, "open.db").absolutePath)
			var dbs = ok("list_databases").getJSONArray("databases")
			assertEquals(dbs.toString(), 2, dbs.length())
			assertEquals(File(real, "open.db").absolutePath, dbs.getJSONObject(0).getString("path"))
			assertTrue(dbs.getJSONObject(0).getBoolean("available"))
			assertFalse(dbs.getJSONObject(1).getBoolean("available"))
			assertTrue(dbs.getJSONObject(1).getString("path").endsWith("closed.db"))

			// and the other way round: the connection reports the link, the folder is the real one
			engine.appConnections.clear()
			dir = real
			engine.appConnections += conn(2, File(link.toFile(), "open.db").absolutePath)
			dbs = ok("list_databases").getJSONArray("databases")
			assertEquals(dbs.toString(), 2, dbs.length())
			assertEquals(File(link.toFile(), "open.db").absolutePath, dbs.getJSONObject(0).getString("path"))
		} finally {
			root.toFile().deleteRecursively()
		}
	}

	@Test fun listConnectionsEncodesBigIntegersAsStrings() {
		engine.appConnections += conn(1, "/data/a.db", closing = true)
		val c = ok("list_connections").getJSONArray("connections").getJSONObject(0)
		assertEquals(1, c.getInt("id"))
		assertTrue(c.getBoolean("closing"))
		assertEquals("1700000000000000001", c.getString("opened_at_epoch_nanos"))
	}

	@Test fun everyDatabaseToolRefusesAnUnknownPathBeforeTheEngine() {
		engine.appConnections += conn(1, "/data/a.db")
		val cases =
			listOf(
				"get_schema" to JSONObject(),
				"query" to JSONObject().put("sql", "select 1"),
				"explain_query_plan" to JSONObject().put("sql", "select 1"),
				"get_stats" to JSONObject(),
				"integrity_check" to JSONObject(),
				"execute" to JSONObject().put("sql", "delete from t"),
			)
		for ((name, extra) in cases) {
			for (bad in listOf("/data/other.db", "", "/data/a.db-wal")) {
				val r = runTool(tools, name, db(bad).also { o -> extra.keys().forEach { k -> o.put(k, extra.get(k)) } })
				assertTrue("$name $bad", r.getBoolean("isError"))
			}
			val missing = runTool(tools, name, extra)
			assertTrue(name, missing.getBoolean("isError"))
		}
		assertTrue(engine.openedServerConnections.isEmpty())
		assertEquals(0, engine.openAttempts)
	}

	@Test fun aQueryRefusesAPathWhoseLastAppConnectionClosedAfterTheFirstCheck() {
		engine.appConnections += conn(1, "/data/a.db")
		// the app closes its last connection to a.db right after checkedPath's snapshot
		val racing =
			object : DebugEngine by engine {
				private var snapshots = 0

				override fun connections() =
					engine.connections().also {
						if (++snapshots ==
							1
						) {
							engine.appConnections.removeAll { c -> c.path == "/data/a.db" }
						}
					}
			}
		engine.appConnections += conn(2, "/data/b.db")
		val r = runTool(DatabaseTools(racing, dir, { now }), "query", db().put("sql", "select 1"))
		assertTrue(r.getBoolean("isError"))
		assertTrue(
			r.toString(),
			r
				.getJSONArray("content")
				.getJSONObject(0)
				.getString("text")
				.startsWith("Unknown database"),
		)
		assertTrue(engine.openedServerConnections.isEmpty())
		assertEquals(0, engine.openAttempts)
	}

	@Test fun aQueryRefusesAPathWhoseLastAppConnectionBeganClosingAfterTheFirstCheck() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.appConnections += conn(2, "/data/b.db")
		// the app begins closing its last connection to a.db right after checkedPath's snapshot; it stays listed
		val racing =
			object : DebugEngine by engine {
				private var snapshots = 0

				override fun connections() =
					engine.connections().also {
						if (++snapshots == 1) {
							engine.appConnections.replaceAll { c -> if (c.path == "/data/a.db") c.copy(closing = true) else c }
						}
					}
			}
		val r = runTool(DatabaseTools(racing, dir, { now }), "query", db().put("sql", "select 1"))
		assertTrue(r.toString(), r.getBoolean("isError"))
		assertTrue(
			r.toString(),
			r
				.getJSONArray("content")
				.getJSONObject(0)
				.getString("text")
				.startsWith("Unknown database"),
		)
		assertEquals(emptyList<Pair<String, Boolean>>(), engine.openedServerConnections)
		assertEquals(0, engine.openAttempts)
	}

	@Test fun emptyPathOfAnInMemoryConnectionIsNotOpenable() {
		engine.appConnections += conn(1, "")
		assertTrue(runTool(tools, "get_stats", db("")).getBoolean("isError"))
		assertTrue(engine.openedServerConnections.isEmpty())
		assertEquals(0, engine.openAttempts)
	}

	@Test fun queryOpensReadOnlyAndPages() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.answer = { _, _, _, _ -> QueryResult(listOf("n"), (1L..5L).map { listOf(it) }, 0, false) }
		val r = ok("query", db().put("sql", "select n from t").put("max_rows", 2).put("offset", 1))
		assertEquals(listOf(listOf("/data/a.db", false)), engine.openedServerConnections.map { listOf(it.first, it.second) })
		assertEquals(2, r.getInt("row_count"))
		assertEquals(2, r.getJSONArray("rows").getJSONArray(0).getInt(0))
		assertTrue(r.getBoolean("has_more"))
		assertEquals(3, r.getInt("next_offset"))
		assertTrue(r.getString("note").contains("re-runs"))
		assertTrue(
			tools
				.tools()
				.first { it.name == "query" }
				.description
				.contains("re-runs"),
		)
	}

	@Test fun toolDescriptionsStateTheLimitsAnAgentMustPlanAround() {
		val descriptions = tools.tools().associate { it.name to it.description }
		// The server's own connection lacks what the app registers per connection (sqlite-js, requery custom functions).
		for (name in listOf("query", "explain_query_plan")) {
			assertTrue(name, descriptions.getValue(name).contains("Functions the app adds to its own connections"))
			assertTrue(name, descriptions.getValue(name).contains("no such function"))
		}
		assertTrue(descriptions.getValue("query").contains("compute in plain SQL"))
		// AI-Core shows the model only the first 200 characters, the app's name included: the statements that find a slow
		// query or damaged data, and the counters, must come before the limits.
		val queryStart = descriptions.getValue("query").take(150)
		for (sql in listOf("EXPLAIN QUERY PLAN", "PRAGMA integrity_check", "PRAGMA foreign_key_check")) {
			assertTrue(queryStart, queryStart.contains(sql))
		}
		val eventsStart = descriptions.getValue("get_events").take(150)
		assertTrue(eventsStart, eventsStart.contains("what it cost (counters)"))
		assertTrue(eventsStart, eventsStart.contains("Pass the returned next as after and the returned run as run to continue"))
		// get_schema has no offset, and either limit can leave entries out.
		val schema = descriptions.getValue("get_schema")
		assertTrue(schema, schema.contains("past the first ${DatabaseTools.MAX_ROWS}"))
		assertTrue(schema, schema.contains("past about 4 MiB of cell bytes"))
		assertTrue(schema, schema.contains("page through sqlite_master with query (ORDER BY type, name, the order get_schema uses)"))
		assertTrue(schema, schema.contains("counts characters, not bytes"))
		// A full integrity_check evaluates the app's index functions; quick_check does not.
		val integrity = descriptions.getValue("integrity_check")
		assertTrue(integrity, integrity.contains("Both checks fail with \"unknown function\" when a CHECK constraint"))
		assertTrue(integrity, integrity.contains("NOT NULL virtual generated column"))
		assertTrue(integrity, integrity.contains("full integrity_check also fails on an index"))
		assertTrue(integrity, integrity.contains("partial index"))
		assertTrue(integrity, integrity.contains("quick_check does not fail on those two"))
	}

	@Test fun queryChecksItsArguments() {
		engine.appConnections += conn(1, "/data/a.db")

		fun bad(vararg kv: Pair<String, Any>) =
			assertTrue(
				kv.toString(),
				runTool(tools, "query", db().also { o -> kv.forEach { o.put(it.first, it.second) } }).getBoolean("isError"),
			)
		bad()
		bad("sql" to "x", "max_rows" to 1001)
		bad("sql" to "x", "max_rows" to 0)
		bad("sql" to "x", "offset" to -1)
		bad("sql" to "x", "max_rows" to 1.5)
		bad("sql" to "x", "args" to "nope")
		bad("sql" to "x", "args" to JSONArray().put(JSONObject()))
		bad("sql" to "x", "args" to JSONObject().put("a", JSONArray()))
		bad("sql" to "x", "args" to JSONObject().put("", 1))
		assertTrue(engine.openedServerConnections.isEmpty())
		assertEquals(0, engine.openAttempts)
	}

	@Test fun queryBindsArgsByType() {
		engine.appConnections += conn(1, "/data/a.db")
		var got: List<Any?> = emptyList()
		engine.answer = { _, _, _, a ->
			got = a
			QueryResult(emptyList(), emptyList(), 0, false)
		}
		ok(
			"query",
			db().put("sql", "x").put(
				"args",
				JSONArray()
					.put(JSONObject.NULL)
					.put(3)
					.put(2.5)
					.put("s")
					.put(true),
			),
		)
		assertEquals(listOf(null, 3L, 2.5, "s", 1L), got)
		assertEquals("an array binds by position", null, engine.lastArgNames)
	}

	@Test fun queryErrorsCarryTheSqliteCode() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.answer = { _, _, _, _ -> throw DebugEngineException(DebugEngineException.SQLITE_AUTH, "not authorized") }
		val r = runTool(tools, "query", db().put("sql", "delete from t"))
		assertTrue(r.getBoolean("isError"))
		assertEquals(23, r.getJSONObject("structuredContent").getInt("sqlite_code"))
	}

	@Test fun deadlineIsFiftySecondsAhead() {
		engine.appConnections += conn(1, "/data/a.db")
		var deadline = 0L
		val real = engine
		engine.answer = { _, _, _, _ -> QueryResult(emptyList(), emptyList(), 0, false) }
		// the fake ignores the deadline, so check the arithmetic through the constant and a wrapper engine
		val wrapper =
			object : org.appdevforall.sqlitedebugger.engine.DebugEngine by real {
				override fun openServerConnection(
					path: String,
					writable: Boolean,
				) = real.openServerConnection(path, writable).let { c ->
					object : org.appdevforall.sqlitedebugger.engine.ServerConnection by c {
						override fun query(
							sql: String,
							args: List<Any?>,
							argNames: List<String>?,
							offset: Long,
							limits: org.appdevforall.sqlitedebugger.engine.QueryLimits,
							deadlineMillis: Long,
						): QueryResult {
							deadline = deadlineMillis
							return c.query(sql, args, argNames, offset, limits, deadlineMillis)
						}

						override fun suggestIndexes(
							sql: String,
							sample: Int,
							deadlineMillis: Long,
						) = c.suggestIndexes(sql, sample, deadlineMillis)
					}
				}
			}
		ok("query", db().put("sql", "x"), DatabaseTools(wrapper, null, { now }))
		assertEquals(now + 50_000, deadline)
	}

	/** [engine], refusing like the native one to start a query whose deadline has passed. */
	private fun nativeDeadline(clock: () -> Long) =
		object : DebugEngine by engine {
			override fun openServerConnection(
				path: String,
				writable: Boolean,
			) = engine.openServerConnection(path, writable).let { c ->
				object : ServerConnection by c {
					override fun query(
						sql: String,
						args: List<Any?>,
						argNames: List<String>?,
						offset: Long,
						limits: QueryLimits,
						deadlineMillis: Long,
					): QueryResult {
						if (clock() >= deadlineMillis) {
							throw DebugEngineException(
								DebugEngineException.SQLITE_INTERRUPT,
								"the time limit passed before the query started",
							)
						}
						return c.query(sql, args, argNames, offset, limits, deadlineMillis)
					}

					override fun suggestIndexes(
						sql: String,
						sample: Int,
						deadlineMillis: Long,
					) = c.suggestIndexes(sql, sample, deadlineMillis)
				}
			}
		}

	/**
	 * Runs tool [name] while another call holds the lock: it waits for it [waitMs] of the fake clock
	 * (in the idle check, its first wait), then its query is answered by [then]. Returns its result.
	 */
	private fun queuedBehindAnotherCall(
		waitMs: Long,
		then: () -> QueryResult,
		name: String = "query",
		args: JSONObject = db().put("sql", "select 1"),
	): JSONObject {
		engine.appConnections += conn(1, "/data/a.db")
		val time = AtomicLong(now)
		val holding = CountDownLatch(1)
		val release = CountDownLatch(1)
		engine.answer = { _, _, sql, _ ->
			if (sql == "slow") {
				holding.countDown()
				release.await()
				QueryResult(emptyList(), emptyList(), 0, false)
			} else {
				then()
			}
		}
		val t = DatabaseTools(nativeDeadline(time::get), null, time::get)
		val slow = Thread({ ok("query", db().put("sql", "slow"), t) }, "dbtools-slow")
		var result: JSONObject? = null
		val queued = Thread({ result = runTool(t, name, args) }, "dbtools-queued")
		try {
			slow.start()
			assertTrue("the slow call never reached the engine", holding.await(10, TimeUnit.SECONDS))
			queued.start()
			// The slow call holds the tools' lock, and has already loaded every class on the path, so a wait is the lock's
			val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
			while (!waitsForTheLock(queued)) {
				assertTrue("the queued call never blocked on the lock: ${queued.state}", System.nanoTime() < giveUp)
				Thread.sleep(5)
			}
			time.addAndGet(waitMs)
		} finally {
			release.countDown()
			queued.takeIf { it.state != Thread.State.NEW }?.join(10_000)
			slow.takeIf { it.state != Thread.State.NEW }?.join(10_000)
		}
		assertFalse("the queued call did not finish", queued.isAlive)
		assertFalse("the slow call did not finish", slow.isAlive)
		return result!!
	}

	private fun waitsForTheLock(t: Thread) =
		t.state == Thread.State.TIMED_WAITING || t.state == Thread.State.WAITING || t.state == Thread.State.BLOCKED

	/**
	 * [engine] with queries that each take [runMs] of the fake clock, as the native one stops a query at its deadline
	 * and refuses to start one past it. [started] lists the queries that began.
	 */
	private fun slowQueries(
		runMs: Long,
		started: MutableList<String>,
	) = object : DebugEngine by engine {
		override fun openServerConnection(
			path: String,
			writable: Boolean,
		) = engine.openServerConnection(path, writable).let { c ->
			object : ServerConnection by c {
				override fun query(
					sql: String,
					args: List<Any?>,
					argNames: List<String>?,
					offset: Long,
					limits: QueryLimits,
					deadlineMillis: Long,
				): QueryResult {
					if (now >= deadlineMillis) {
						throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the time limit passed before the query started")
					}
					started += sql
					if (now + runMs >= deadlineMillis) {
						now = deadlineMillis
						throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query ran past its time limit")
					}
					now += runMs
					return c.query(sql, args, argNames, offset, limits, deadlineMillis)
				}

				override fun suggestIndexes(
					sql: String,
					sample: Int,
					deadlineMillis: Long,
				) = c.suggestIndexes(sql, sample, deadlineMillis)
			}
		}
	}

	private fun post(
		t: DatabaseTools,
		vararg sql: String,
	): JSONArray {
		val protocol = McpProtocol(t.tools(), "test", { "s" }, 4, DatabaseTools.DEADLINE_MS) { now }
		val session = protocol.post(initBody(), null, null).headers[McpProtocol.SESSION_HEADER]!!
		val batch = JSONArray()
		sql.forEachIndexed { i, text ->
			val args = db().put("sql", text)
			val params = JSONObject().put("name", "query").put("arguments", args)
			batch.put(
				JSONObject()
					.put("jsonrpc", "2.0")
					.put("id", i)
					.put("method", "tools/call")
					.put("params", params),
			)
		}
		return JSONArray(protocol.post(batch.toString(), session, null).body!!)
	}

	private fun initBody() =
		JSONObject()
			.put("jsonrpc", "2.0")
			.put("id", 1)
			.put("method", "initialize")
			.put("params", JSONObject().put("protocolVersion", "2025-06-18"))
			.toString()

	private fun resultText(reply: JSONObject) =
		reply
			.getJSONObject("result")
			.getJSONArray("content")
			.getJSONObject(0)
			.getString("text")

	@Test fun aBatchOfSlowCallsEndsWithinOneDeadlineAndTheLateCallsFailAtOnce() {
		engine.appConnections += conn(1, "/data/a.db")
		val started = mutableListOf<String>()
		val t = DatabaseTools(slowQueries(20_000, started), dir, { now })
		val start = now
		val replies = post(t, "q1", "q2", "q3", "q4", "q5")
		assertEquals("one deadline for the POST, not one per call", DatabaseTools.DEADLINE_MS, now - start)
		assertEquals(listOf("q1", "q2", "q3"), started) // q3 ran into the deadline; q4 and q5 never started
		assertFalse(replies.getJSONObject(1).getJSONObject("result").getBoolean("isError"))
		assertEquals("the query ran past its time limit", resultText(replies.getJSONObject(2)))
		for (i in 3..4) {
			assertTrue(replies.getJSONObject(i).getJSONObject("result").getBoolean("isError"))
			assertEquals("the time limit passed before the query started", resultText(replies.getJSONObject(i)))
		}
	}

	@Test fun aSingleCallKeepsItsOwnFullDeadlineAndEachPostStartsANewOne() {
		engine.appConnections += conn(1, "/data/a.db")
		val started = mutableListOf<String>()
		val t = DatabaseTools(slowQueries(20_000, started), dir, { now })
		val start = now
		assertFalse(post(t, "q1").getJSONObject(0).getJSONObject("result").getBoolean("isError"))
		assertEquals(20_000, now - start)
		assertFalse("a new POST has a new deadline", post(t, "q2").getJSONObject(0).getJSONObject("result").getBoolean("isError"))
		assertEquals(40_000, now - start)
		val slow = DatabaseTools(slowQueries(DatabaseTools.DEADLINE_MS + 1, started), dir, { now })
		val before = now
		val r = post(slow, "q3").getJSONObject(0)
		assertEquals("the query ran past its time limit", resultText(r))
		assertEquals(DatabaseTools.DEADLINE_MS, now - before)
	}

	private val answersEmpty: () -> QueryResult = { QueryResult(emptyList(), emptyList(), 0, false) }

	private val ranPastItsLimit: () -> QueryResult = {
		throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query ran past its time limit")
	}

	private fun errorText(r: JSONObject): String {
		assertTrue(r.toString(), r.getBoolean("isError"))
		return r.getJSONArray("content").getJSONObject(0).getString("text")
	}

	@Test(timeout = 10_000)
	fun aCallWhoseTimeRanOutWaitingForAnotherCallSaysSo() {
		val r = queuedBehindAnotherCall(DatabaseTools.DEADLINE_MS + 1, answersEmpty)
		assertEquals(
			"the time limit passed before the query started (this call waited 50.001 s of its 50 s for another tool call to finish; " +
				"tool calls run one at a time, so retry it)",
			errorText(r),
		)
		assertEquals(DebugEngineException.SQLITE_INTERRUPT, r.getJSONObject("structuredContent").getInt("sqlite_code"))
	}

	@Test(timeout = 10_000)
	fun aCallThatWaitedHalfItsTimeLimitSaysSo() {
		val r = queuedBehindAnotherCall(DatabaseTools.DEADLINE_MS / 2, ranPastItsLimit)
		assertTrue(errorText(r), errorText(r).startsWith("the query ran past its time limit (this call waited 25.0 s of its 50 s"))
	}

	@Test(timeout = 10_000)
	fun getStatsCountsTheWaitForTheLockInItsTimeLimit() {
		val r = queuedBehindAnotherCall(DatabaseTools.DEADLINE_MS, answersEmpty, "get_stats", db())
		val text = errorText(r)
		assertTrue(text, text.startsWith("the time limit passed before the query started (this call waited 50.0 s of its 50 s"))
	}

	@Test(timeout = 10_000)
	fun aQueryThatUsedMostOfItsOwnTimeIsNotTiedToTheWait() {
		val r = queuedBehindAnotherCall(10_000, ranPastItsLimit)
		assertEquals("the query ran past its time limit", errorText(r))
	}

	@Test fun jsonEncodesNonFiniteDoublesBigIntegersAndBlobs() {
		engine.appConnections += conn(1, "/data/a.db")
		val big = 9_007_199_254_740_993L
		engine.answer = { _, _, _, _ ->
			QueryResult(
				listOf("a", "b", "c", "d", "e", "f", "g", "h"),
				listOf(
					listOf(
						Double.NaN,
						Double.POSITIVE_INFINITY,
						Double.NEGATIVE_INFINITY,
						big,
						-big,
						9_007_199_254_740_992L,
						byteArrayOf(1, 2, 3),
						null,
					),
				),
				0,
				false,
			)
		}
		val row = ok("query", db().put("sql", "x")).getJSONArray("rows").getJSONArray(0)
		assertEquals("NaN", row.get(0))
		assertEquals("Infinity", row.get(1))
		assertEquals("-Infinity", row.get(2))
		assertEquals("9007199254740993", row.get(3))
		assertEquals("-9007199254740993", row.get(4))
		assertEquals(9_007_199_254_740_992L, row.getLong(5))
		val blob = row.getJSONObject(6)
		assertEquals("010203", blob.getString("hex"))
		assertEquals(3, blob.getInt("bytes"))
		assertFalse(blob.getBoolean("truncated"))
		assertTrue(row.isNull(7))
		assertEquals(true, (DatabaseTools.encodeValue(ByteArray(8), truncated = true) as JSONObject).getBoolean("truncated"))
		assertEquals(false, (DatabaseTools.encodeValue(ByteArray(1024)) as JSONObject).getBoolean("truncated"))
		assertEquals(1.5, DatabaseTools.encodeValue(1.5))
	}

	@Test fun aBlobExactlyAtTheLimitIsNotTruncatedButOneByteMoreIs() {
		engine.appConnections += conn(1, "/data/a.db")
		val whole = ByteArray(DatabaseTools.MAX_BLOB_BYTES)
		val cut = ByteArray(DatabaseTools.MAX_BLOB_BYTES) // the engine kept maxBlobBytes of a longer value
		engine.answer = { _, _, _, _ ->
			QueryResult(listOf("a", "b"), listOf(listOf(whole, cut)), 1, false, setOf(1L))
		}
		val r = ok("query", db().put("sql", "x"))
		val row = r.getJSONArray("rows").getJSONArray(0)
		assertFalse(row.getJSONObject(0).getBoolean("truncated"))
		assertTrue(row.getJSONObject(1).getBoolean("truncated"))
		assertEquals(1, r.getInt("truncated_cells"))
	}

	private fun cutCells(r: JSONObject): List<Pair<Int, Int>> =
		r.getJSONArray("truncated_cell_indexes").let { a ->
			(0 until a.length()).map { a.getJSONArray(it).let { p -> p.getInt(0) to p.getInt(1) } }
		}

	@Test fun queryListsExactlyTheCutCellsTextAndBlobAlike() {
		engine.appConnections += conn(1, "/data/a.db")
		val cutText = "x".repeat(DatabaseTools.MAX_TEXT_BYTES)
		val cutBlob = ByteArray(DatabaseTools.MAX_BLOB_BYTES)
		engine.answer = { _, _, _, _ ->
			QueryResult(
				listOf("a", "b", "c"),
				listOf(listOf(cutText, "short", cutText), listOf("short", cutBlob, 5L), listOf("short", "short", "short")),
				3,
				false,
				setOf(0L, 2L, 4L),
			)
		}
		val r = ok("query", db().put("sql", "x"))
		assertEquals(listOf(0 to 0, 0 to 2, 1 to 1), cutCells(r))
		assertEquals(3, r.getInt("truncated_cells"))
		val rows = r.getJSONArray("rows")
		assertEquals("a TEXT cell stays a string", cutText, rows.getJSONArray(0).get(0))
		assertTrue(rows.getJSONArray(1).getJSONObject(1).getBoolean("truncated"))
	}

	@Test fun queryListsNoCutCellsWhenNothingWasCut() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.answer = { _, _, _, _ -> QueryResult(listOf("a"), listOf(listOf("x")), 0, false) }
		val r = ok("query", db().put("sql", "x"))
		assertEquals(0, r.getJSONArray("truncated_cell_indexes").length())
		assertEquals(0, r.getInt("truncated_cells"))
	}

	@Test fun explainAndIntegrityCheckListCutCellsAndGetSchemaDoesNot() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith(
			"EXPLAIN" to
				QueryResult(listOf("id", "parent", "notused", "detail"), listOf(listOf(2L, 0L, 0L, "SCAN t")), 1, false, setOf(3L)),
			"PRAGMA quick_check" to QueryResult(listOf("quick_check"), listOf(listOf("ok"), listOf("bad")), 1, false, setOf(1L)),
			"SELECT type" to
				QueryResult(listOf("type", "name", "tbl_name", "sql"), listOf(listOf("table", "t", "t", "CREATE")), 1, false, setOf(3L)),
		)
		val plan = ok("explain_query_plan", db().put("sql", "select 1"))
		assertEquals(listOf(0 to 3), cutCells(plan))
		assertEquals(1, plan.getInt("truncated_cells"))
		val check = ok("integrity_check", db())
		assertEquals(listOf(1 to 0), cutCells(check))
		assertEquals(1, check.getInt("truncated_cells"))
		val schema = ok("get_schema", db())
		assertFalse("each entry says whether it was cut", schema.has("truncated_cell_indexes"))
		assertTrue(schema.getJSONArray("tables").getJSONObject(0).getBoolean("truncated"))
	}

	@Test fun theToolDescriptionsExplainTheCutCellList() {
		val byName = tools.tools().associateBy { it.name }
		for (name in listOf("query", "explain_query_plan", "integrity_check", "get_schema")) {
			assertTrue(name, byName.getValue(name).description.contains("truncated_cell_indexes"))
		}
		assertTrue(byName.getValue("query").description.contains("a cut BLOB is in the list too"))
	}

	@Test fun aResultStopsAtTheTotalBudgetAndPages() {
		engine.appConnections += conn(1, "/data/a.db")
		val big = "x".repeat(3 * 1024 * 1024)
		engine.answer = { _, _, _, _ -> QueryResult(listOf("v"), listOf(listOf(big), listOf(big), listOf(big)), 0, false) }
		val r = ok("query", db().put("sql", "x"))
		assertEquals(1, r.getInt("row_count"))
		assertTrue(r.getBoolean("has_more"))
		assertEquals(1, r.getInt("next_offset"))
		val next = ok("query", db().put("sql", "x").put("offset", 1))
		assertEquals(1, next.getInt("row_count"))
		assertEquals(2, next.getInt("next_offset"))
		assertEquals(4 * 1024 * 1024, DatabaseTools.MAX_TOTAL_BYTES)
	}

	@Test fun getSchemaGroupsByType() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith(
			"SELECT type" to
				QueryResult(
					listOf("type", "name", "tbl_name", "sql"),
					listOf(
						listOf("index", "i1", "t", "CREATE INDEX i1 ON t(a)"),
						listOf("table", "t", "t", "CREATE TABLE t(a)"),
						listOf("trigger", "tr", "t", "CREATE TRIGGER tr ..."),
						listOf("view", "v", "v", "CREATE VIEW v AS ..."),
					),
					0,
					false,
				),
		)
		val r = ok("get_schema", db())
		assertEquals("t", r.getJSONArray("tables").getJSONObject(0).getString("name"))
		assertEquals("CREATE INDEX i1 ON t(a)", r.getJSONArray("indexes").getJSONObject(0).getString("sql"))
		assertEquals(1, r.getJSONArray("views").length())
		assertEquals(1, r.getJSONArray("triggers").length())
		assertTrue(seenSql.single().contains("FROM sqlite_master"))
		assertFalse(seenSql.single().contains("sqlite_schema")) // an alias that needs SQLite 3.33
		assertFalse(r.getBoolean("truncated"))
		assertEquals(0, r.getInt("truncated_cells"))
		assertFalse(r.getJSONArray("tables").getJSONObject(0).getBoolean("truncated"))
	}

	@Test fun getSchemaSaysWhichCreateStatementWasCut() {
		engine.appConnections += conn(1, "/data/a.db")
		// the engine kept MAX_SCHEMA_SQL_BYTES of a longer statement
		val cut = "CREATE VIEW big AS SELECT " + "1 + ".repeat((DatabaseTools.MAX_SCHEMA_SQL_BYTES - 26) / 4)
		answerWith(
			"SELECT type" to
				QueryResult(
					listOf("type", "name", "tbl_name", "sql"),
					listOf(listOf("table", "t", "t", "CREATE TABLE t(a)"), listOf("view", "big", "big", cut)),
					1,
					false,
					setOf(7L), // row 1, column 3
				),
		)
		val r = ok("get_schema", db())
		assertTrue("a cut CREATE statement makes the result truncated", r.getBoolean("truncated"))
		assertEquals(1, r.getInt("truncated_cells"))
		assertTrue(r.getJSONArray("views").getJSONObject(0).getBoolean("truncated"))
		assertEquals(cut, r.getJSONArray("views").getJSONObject(0).getString("sql"))
		assertFalse(r.getJSONArray("tables").getJSONObject(0).getBoolean("truncated"))
	}

	@Test fun getSchemaIsTruncatedPastMaxRowsEntries() {
		engine.appConnections += conn(1, "/data/a.db")
		val rows = (0..DatabaseTools.MAX_ROWS).map { listOf("table", "t$it", "t$it", "CREATE TABLE t$it(a)") }
		answerWith("SELECT type" to QueryResult(listOf("type", "name", "tbl_name", "sql"), rows, 0, false))
		val r = ok("get_schema", db())
		assertEquals(DatabaseTools.MAX_ROWS, r.getJSONArray("tables").length())
		assertTrue(r.getBoolean("truncated"))
		assertEquals(0, r.getInt("truncated_cells"))
	}

	@Test fun getSchemaIsTruncatedWhenTheResultBudgetIsSpent() {
		engine.appConnections += conn(1, "/data/a.db")
		// statements at the per-cell limit: the 4 MiB budget ends the result long before MAX_ROWS entries
		val big = "CREATE VIEW v AS SELECT '" + "x".repeat(DatabaseTools.MAX_SCHEMA_SQL_BYTES - 27) + "'"
		val rows = (0 until 70).map { listOf("view", "v$it", "v$it", big) }
		answerWith("SELECT type" to QueryResult(listOf("type", "name", "tbl_name", "sql"), rows, 0, false))
		val r = ok("get_schema", db())
		val views = r.getJSONArray("views").length()
		assertTrue("$views views", views in 1 until DatabaseTools.MAX_TOTAL_BYTES / DatabaseTools.MAX_SCHEMA_SQL_BYTES)
		assertTrue(r.getBoolean("truncated"))
		assertEquals(0, r.getInt("truncated_cells"))
	}

	@Test fun explainQueryPlanPrefixesTheSql() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith(
			"EXPLAIN QUERY PLAN" to
				QueryResult(
					listOf("id", "parent", "notused", "detail"),
					listOf(listOf(3L, 0L, 0L, "SCAN t")),
					0,
					false,
				),
		)
		val plan = ok("explain_query_plan", db().put("sql", "select * from t")).getJSONArray("plan")
		assertEquals("SCAN t", plan.getJSONObject(0).getString("detail"))
		assertEquals("EXPLAIN QUERY PLAN select * from t", seenSql.single())
	}

	@Test fun explainQueryPlanWithTreeReturnsTheTreeInstead() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.treeAnswer = { path, sql -> "tree of $sql in $path" }
		val r = ok("explain_query_plan", db().put("sql", "delete from t").put("tree", true))
		assertEquals("tree of delete from t in /data/a.db", r.getString("tree"))
		assertFalse("no plan with it", r.has("plan"))
		assertTrue("no statement was run", seenSql.isEmpty())

		engine.treeAnswer = { _, _ -> null }
		val none = runTool(tools, "explain_query_plan", db().put("sql", "pragma user_version").put("tree", true))
		assertTrue(none.toString(), none.toString().contains("only for SELECT, INSERT, UPDATE, DELETE"))
		val bad = runTool(tools, "explain_query_plan", db().put("sql", "select 1").put("tree", "yes"))
		assertTrue(bad.toString(), bad.toString().contains("tree must be true or false."))
	}

	@Test fun getStatsCountsRowsUnderTenTables() {
		engine.appConnections += conn(1, "/data/a.db")

		fun one(v: Long) = QueryResult(listOf("x"), listOf(listOf(v)), 0, false)
		answerWith(
			"PRAGMA page_count" to one(10),
			"PRAGMA page_size" to one(4096),
			"PRAGMA freelist_count" to one(2),
			"SELECT name" to QueryResult(listOf("name"), listOf(listOf("a\"b"), listOf("c")), 0, false),
			"SELECT COUNT" to one(7),
		)
		val r = ok("get_stats", db())
		assertEquals(10, r.getInt("page_count"))
		assertEquals(4096, r.getInt("page_size"))
		assertEquals(2, r.getInt("freelist_count"))
		assertEquals(40960, r.getInt("size_bytes"))
		assertEquals(7, r.getJSONObject("row_counts").getInt("a\"b"))
		assertTrue(seenSql.contains("SELECT COUNT(*) FROM \"a\"\"b\""))
		assertTrue(seenSql.any { it.contains("FROM sqlite_master") })
		assertTrue(seenSql.none { it.contains("sqlite_schema") })
	}

	@Test fun getStatsKeepsUserTablesThatOnlyLookLikeTheReservedPrefix() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith("SELECT name" to QueryResult(listOf("name"), listOf(listOf("sqlitecache")), 0, false))
		val r = ok("get_stats", db())
		// "_" is a wildcard in LIKE: without the escape, sqlitecache would be left out of the listing
		val listing = seenSql.single { it.startsWith("SELECT name FROM sqlite_master") }
		assertTrue(listing, listing.contains("NOT LIKE 'sqlite\\_%' ESCAPE '\\'"))
		assertTrue(r.getJSONObject("row_counts").has("sqlitecache"))
	}

	@Test fun getStatsSkipsCountsFromTenTables() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith("SELECT name" to QueryResult(listOf("name"), (1..10).map { listOf("t$it") }, 0, false))
		val r = ok("get_stats", db())
		assertFalse(r.has("row_counts"))
		assertTrue(r.has("row_counts_skipped"))
		assertTrue(seenSql.none { it.startsWith("SELECT COUNT") })
	}

	@Test fun getStatsSaysAtLeastWhenTheTableListHitTheCap() {
		engine.appConnections += conn(1, "/data/a.db")
		val names = (1..DatabaseTools.MAX_ROWS + 5).map { listOf("t$it") }
		answerWith("SELECT name" to QueryResult(listOf("name"), names, 0, false))
		val capped = ok("get_stats", db()).getString("row_counts_skipped")
		assertTrue(capped, capped.startsWith("The database has at least ${DatabaseTools.MAX_ROWS} tables;"))
		answerWith("SELECT name" to QueryResult(listOf("name"), names.take(DatabaseTools.MAX_ROWS - 1), 0, false))
		val exact = ok("get_stats", db()).getString("row_counts_skipped")
		assertTrue(exact, exact.startsWith("The database has ${DatabaseTools.MAX_ROWS - 1} tables;"))
	}

	@Test fun integrityCheckIsQuickUnlessAskedForFull() {
		engine.appConnections += conn(1, "/data/a.db")
		answerWith("PRAGMA" to QueryResult(listOf("quick_check"), listOf(listOf("ok")), 0, false))
		val quick = ok("integrity_check", db())
		assertTrue(quick.getBoolean("ok"))
		assertEquals("quick_check", quick.getString("check"))
		ok("integrity_check", db().put("full", true))
		assertEquals(listOf("PRAGMA quick_check", "PRAGMA integrity_check"), seenSql)
		answerWith("PRAGMA" to QueryResult(listOf("c"), listOf(listOf("row 1 missing from index i1")), 0, false))
		assertFalse(ok("integrity_check", db()).getBoolean("ok"))
	}

	@Test fun getEventsReturnsCursorDroppedAndTurnsOnExpansion() {
		assertFalse(engine.clientConnected)
		engine.addEvent(EventKind.STATEMENT, "select 1")
		engine.addEvent(EventKind.PROFILE, "select 1", durationNanos = 99)
		engine.addEvent(EventKind.STATEMENT, "select 2")
		engine.dropOldest(1)
		val t = tools
		val first = ok("get_events", t = t)
		assertTrue(engine.clientConnected)
		assertEquals(1, first.getInt("dropped"))
		assertEquals(3, first.getInt("next"))
		val events = first.getJSONArray("events")
		assertEquals(2, events.length())
		assertEquals("profile", events.getJSONObject(0).getString("kind"))
		assertEquals(99, events.getJSONObject(0).getInt("duration_nanos"))
		assertTrue(events.getJSONObject(1).isNull("duration_nanos"))
		val second = ok("get_events", JSONObject().put("after", 3), t)
		assertEquals(0, second.getJSONArray("events").length())
		assertEquals(0, second.getInt("dropped"))
		assertEquals(3, second.getInt("next"))
		t.onServerStopped()
		assertFalse(engine.clientConnected)
	}

	private fun seqs(r: JSONObject) = r.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("seq") } }

	private fun addStatements(count: Int) = repeat(count) { engine.addEvent(EventKind.STATEMENT, "select ${it + 1}") }

	@Test fun getEventsCarriesTheRunAndNoResetForACaughtUpCursor() {
		addStatements(3)
		val t = tools
		val first = ok("get_events", t = t)
		assertEquals(engine.runId, first.getString("run"))
		assertFalse(first.getBoolean("reset"))
		assertEquals(listOf(1L, 2L, 3L), seqs(first))
		val caughtUp = ok("get_events", JSONObject().put("after", first.getLong("next")).put("run", first.getString("run")), t)
		assertFalse("after equal to the newest seq is a reader that kept up", caughtUp.getBoolean("reset"))
		assertEquals(emptyList<Long>(), seqs(caughtUp))
		assertEquals(3, caughtUp.getInt("next"))
		engine.addEvent(EventKind.STATEMENT, "select 4")
		val more = ok("get_events", JSONObject().put("after", 3).put("run", engine.runId), t)
		assertFalse(more.getBoolean("reset"))
		assertEquals(listOf(4L), seqs(more))
		t.onServerStopped()
	}

	@Test fun getEventsWithAnotherRunReadsFromTheStartAndSaysReset() {
		addStatements(3)
		val t = tools
		val r = ok("get_events", JSONObject().put("after", 3).put("run", "a-run-of-an-earlier-process"), t)
		assertTrue(r.getBoolean("reset"))
		assertEquals("read as if after were 0", listOf(1L, 2L, 3L), seqs(r))
		assertEquals(engine.runId, r.getString("run"))
		t.onServerStopped()
	}

	@Test fun getEventsWithACursorPastTheNewestSaysResetEvenWithoutARun() {
		addStatements(3)
		val t = tools
		val r = ok("get_events", JSONObject().put("after", 4), t)
		assertTrue(r.getBoolean("reset"))
		assertEquals(listOf(1L, 2L, 3L), seqs(r))
		assertEquals(3, r.getInt("next"))
		t.onServerStopped()
	}

	@Test fun anAgentWithACursorFromBeforeAnAppRestartIsToldAndReadsTheNewProcessFromTheStart() {
		addStatements(5)
		val t = tools
		val before = ok("get_events", t = t)
		val oldRun = before.getString("run")
		assertEquals(5, before.getInt("next"))
		engine.restartProcess("run-2")
		addStatements(2)
		val withRun = ok("get_events", JSONObject().put("after", 5).put("run", oldRun), t)
		assertTrue(withRun.getBoolean("reset"))
		assertEquals("run-2", withRun.getString("run"))
		assertEquals(listOf(1L, 2L), seqs(withRun))
		val withoutRun = ok("get_events", JSONObject().put("after", 5), t)
		assertTrue("past the new process's newest seq (2)", withoutRun.getBoolean("reset"))
		assertEquals(listOf(1L, 2L), seqs(withoutRun))
		val next = ok("get_events", JSONObject().put("after", withRun.getLong("next")).put("run", withRun.getString("run")), t)
		assertFalse("the cursor and run from the reset are valid", next.getBoolean("reset"))
		assertEquals(emptyList<Long>(), seqs(next))
		t.onServerStopped()
	}

	@Test fun getEventsRunMustBeAString() {
		val r = runTool(tools, "get_events", JSONObject().put("run", 5))
		assertEquals("run must be a string.", errorText(r))
	}

	@Test fun getEventsDescribesRunAndReset() {
		val tool = tools.tools().single { it.name == "get_events" }
		assertTrue(tool.description.contains("Pass the returned next as after and the returned run as run"))
		assertTrue(tool.description.contains("reset true means the app restarted"))
		assertTrue(
			tool
				.describe()
				.getJSONObject("inputSchema")
				.getJSONObject("properties")
				.has("run"),
		)
	}

	@Test fun aServerConnectionIsDroppedWhenTheAppRecreatesTheDatabase() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		ok("get_stats", db(), t)
		assertEquals(1, engine.openedServerConnections.size)
		// the app closed connection 1, deleted the file and opened a new one: no overlap with {1}
		engine.appConnections.clear()
		engine.appConnections += conn(2, "/data/a.db")
		ok("get_stats", db(), t)
		assertEquals(2, engine.openedServerConnections.size)
		assertEquals(1, engine.closedServerConnections)
	}

	@Test fun aServerConnectionIsKeptWhileASeenAppConnectionRemains() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		ok("get_stats", db(), t)
		engine.appConnections += conn(2, "/data/a.db")
		ok("get_stats", db(), t)
		engine.appConnections.removeAll { it.id == 2L }
		ok("get_stats", db(), t)
		assertEquals(1, engine.openedServerConnections.size)
		assertEquals(0, engine.closedServerConnections)
	}

	@Test fun aServerConnectionIsDroppedWhenNoAppConnectionHasThePathAnyMore() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		ok("get_stats", db(), t)
		engine.appConnections.clear()
		engine.appConnections += conn(3, "/data/b.db")
		assertTrue(runTool(t, "get_stats", db()).getBoolean("isError")) // refused: no longer a known path
		assertEquals(1, engine.closedServerConnections)
	}

	@Test fun boundValuesStopBeingRecordedSixtySecondsAfterTheLastGetEvents() {
		val t = tools
		ok("get_events", t = t)
		assertTrue(engine.clientConnected)
		now += 59_000
		ok("list_connections", t = t)
		assertTrue("still within 60 s", engine.clientConnected)
		ok("get_events", t = t) // renews the 60 s
		now += 59_000
		ok("list_connections", t = t)
		assertTrue(engine.clientConnected)
		now += 2_000
		ok("list_connections", t = t)
		assertFalse("60 s after the last get_events", engine.clientConnected)
		ok("get_events", t = t)
		assertTrue("the next get_events turns it on again", engine.clientConnected)
		now += 61_000
		t.expireIdleClient() // what the timer calls when no tool call comes
		assertFalse(engine.clientConnected)
		t.onServerStopped()
	}

	@Test fun queryBindsAnObjectByName() {
		engine.appConnections += conn(1, "/data/a.db")
		var got: List<Any?> = emptyList()
		engine.answer = { _, _, _, a ->
			got = a
			QueryResult(emptyList(), emptyList(), 0, false)
		}
		ok(
			"query",
			db().put("sql", "x").put(
				"args",
				JSONObject()
					.put(":b", "s")
					.put("a", 1)
					.put("\$c", JSONObject.NULL)
					.put("?2", 2.5),
			),
		)
		val byName = engine.lastArgNames!!.zip(got).toMap()
		assertEquals(mapOf("a" to 1L, ":b" to "s", "\$c" to null, "?2" to 2.5), byName)
		ok("explain_query_plan", db().put("sql", "x").put("args", JSONObject().put("id", 7)))
		assertEquals(listOf("id"), engine.lastArgNames)
		assertEquals(listOf<Any?>(7L), got)
		ok("query", db().put("sql", "x").put("args", JSONObject()))
		assertEquals("an empty object still binds by name: a parameter left out is an error", emptyList<String>(), engine.lastArgNames)
		ok("query", db().put("sql", "x"))
		assertEquals("no args", null, engine.lastArgNames)
	}

	@Test fun queryDescribesBothArgForms() {
		val query = tools.tools().single { it.name == "query" }
		val args = query.inputSchema.getJSONObject("properties").getJSONObject("args")
		assertEquals(listOf("array", "object"), args.getJSONArray("type").let { a -> (0 until a.length()).map { a.getString(it) } })
		for (form in listOf(":name", "@name", "\$name", "?NNN")) assertTrue(form, args.getString("description").contains(form))
		val values = args.getJSONObject("additionalProperties").getJSONArray("type")
		assertEquals(listOf("string", "number", "null"), (0 until values.length()).map { values.getString(it) })
	}

	@Test fun queryReturnsDeclaredTypesAndStorageClasses() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.answer = { _, _, _, _ ->
			QueryResult(
				listOf("id", "r", "s", "b", "e"),
				listOf(listOf(1L, 2.0, "x", byteArrayOf(0x0f, -1), null), listOf("t", null, 3L, 1.5, byteArrayOf())),
				0,
				false,
				declaredTypes = listOf("INTEGER", "REAL", "TEXT", "BLOB", null),
			)
		}
		val r = ok("query", db().put("sql", "x"))
		val types = r.getJSONArray("column_types")
		val declared = (0 until types.length()).map { if (types.isNull(it)) null else types.get(it) }
		assertEquals(listOf<Any?>("INTEGER", "REAL", "TEXT", "BLOB", null), declared)
		val classes = r.getJSONArray("storage_classes").let { a -> (0 until a.length()).map { a.getString(it) } }
		assertEquals(listOf("irtbn", "tnirb"), classes)
		assertTrue(
			"a REAL 2.0 reads as 2 in JSON, so only the storage class tells it from an INTEGER",
			r.toString().contains("[1,2,\"x\""),
		)
		assertEquals(
			"0fff",
			r
				.getJSONArray("rows")
				.getJSONArray(0)
				.getJSONObject(3)
				.getString("hex"),
		)
		assertTrue(r.getJSONArray("rows").getJSONArray(0).isNull(4))
		val description = tools.tools().single { it.name == "query" }.description
		assertTrue(description.contains("storage_classes") && description.contains("column_types") && description.contains("hex"))
	}

	@Test fun queryResultWithoutDeclaredTypesGivesNullForEachColumn() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.answer = { _, _, _, _ -> QueryResult(listOf("a", "b"), listOf(listOf(1L, 2L)), 0, false) }
		val types = ok("query", db().put("sql", "x")).getJSONArray("column_types")
		assertEquals(2, types.length())
		assertTrue(types.isNull(0) && types.isNull(1))
	}

	private fun rowEvent(
		seq: Long,
		number: Long,
		values: List<Any?>,
		cut: Set<Int> = emptySet(),
		columns: Int = values.size,
		sizes: Map<Int, Int> = emptyMap(),
	): Event {
		val row = RowValues(columns, values, cut, sizes)
		return Event(seq, EventKind.ROW, 1, 1, seq, null, "", values.size < columns, true, rows = number, row = row)
	}

	@Test fun getEventsReturnsRowsAndChangeCounts() {
		engine.addEvent(EventKind.STATEMENT, "SELECT id, b FROM t")
		// a BLOB over the value limit keeps no bytes, only its size (#2311)
		engine.addEvent { rowEvent(it, 1, listOf(1L, byteArrayOf()), cut = setOf(1), sizes = mapOf(1 to 300)) }
		engine.addEvent { rowEvent(it, 2, listOf("x"), columns = 2) }
		val counters = StatementCounters(fullScanSteps = 400, sorts = 1, autoIndexRows = null, vmSteps = 4294967294)
		engine.addEvent {
			Event(it, EventKind.PROFILE, 1, 1, it, 5, "SELECT id, b FROM t", false, true, rows = 12, rowsCut = true, counters = counters)
		}
		engine.addEvent { Event(it, EventKind.PROFILE, 1, 1, it, 5, "DELETE FROM t", false, true, rows = 0, changes = 3) }
		engine.addEvent { Event(it, EventKind.PROFILE, 1, 1, it, 5, "SELECT 1", false, true) }
		val events = ok("get_events").getJSONArray("events")
		assertEquals(6, events.length())
		val row1 = events.getJSONObject(1)
		assertEquals("row", row1.getString("kind"))
		assertEquals(1, row1.getInt("row_number"))
		assertEquals(2, row1.getInt("column_count"))
		assertEquals(1L, row1.getJSONArray("values").getLong(0))
		assertEquals("", row1.getJSONArray("values").getJSONObject(1).getString("hex"))
		assertEquals(0, row1.getJSONArray("values").getJSONObject(1).getInt("bytes"))
		assertTrue(row1.getJSONArray("values").getJSONObject(1).getBoolean("truncated"))
		assertEquals("ib", row1.getString("storage_classes"))
		assertEquals(1, row1.getJSONArray("cut_values").getInt(0))
		assertEquals("the cut BLOB's whole size", 300, row1.getJSONArray("cut_sizes").getInt(0))
		assertFalse(row1.getBoolean("truncated"))
		val row2 = events.getJSONObject(2)
		assertEquals("a row whose data reached its limit keeps fewer values", 1, row2.getJSONArray("values").length())
		assertEquals(2, row2.getInt("column_count"))
		assertTrue(row2.getBoolean("truncated"))
		assertEquals(0, row2.getJSONArray("cut_sizes").length())
		val select = events.getJSONObject(3)
		assertEquals(12, select.getInt("rows"))
		assertTrue("a read has no change count", select.isNull("changes"))
		assertTrue(select.getBoolean("rows_cut"))
		val cost = select.getJSONObject("counters")
		assertEquals(400, cost.getInt("full_scan_steps"))
		assertEquals(1, cost.getInt("sorts"))
		assertTrue("a counter the app reset", cost.isNull("auto_index_rows"))
		assertEquals(4294967294, cost.getLong("vm_steps"))
		val delete = events.getJSONObject(4)
		assertEquals(3, delete.getInt("changes"))
		assertEquals(0, delete.getInt("rows"))
		assertFalse(delete.getBoolean("rows_cut"))
		val unseen = events.getJSONObject(5)
		assertTrue("a statement whose start was not seen", unseen.isNull("rows") && unseen.isNull("changes") && unseen.isNull("counters"))
		val statement = events.getJSONObject(0)
		assertFalse(
			"only a profile carries counts",
			statement.has("rows") || statement.has("changes") || statement.has("counters") || statement.has("values"),
		)
	}

	@Test fun getEventsTurnsRowRecordingOnUnlessToldNotTo() {
		val t = tools
		ok("get_events", t = t)
		assertEquals(
			listOf(Triple(DatabaseTools.EVENT_ROWS_PER_STATEMENT, DatabaseTools.EVENT_VALUE_BYTES, DatabaseTools.EVENT_ROW_BYTES)),
			engine.rowCaptureCalls,
		)
		ok("get_events", t = t)
		assertEquals("already on: no second call", 1, engine.rowCaptureCalls.size)
		engine.addEvent(EventKind.STATEMENT, "SELECT 1")
		engine.addEvent { rowEvent(it, 1, listOf(1L)) }
		val r = ok("get_events", JSONObject().put("include_rows", false), t)
		assertEquals(Triple(0, 0, 0), engine.rowCaptureCalls.last())
		assertEquals("row events are left out", listOf("statement"), kinds(r))
		assertEquals("the cursor still passes them", 2, r.getInt("next"))
		ok("get_events", JSONObject().put("include_rows", true), t)
		assertEquals(DatabaseTools.EVENT_ROWS_PER_STATEMENT, engine.rowCaptureCalls.last().first)
		t.onServerStopped()
		assertEquals("the server stopping turns it off", Triple(0, 0, 0), engine.rowCaptureCalls.last())
		assertTrue(runTool(tools, "get_events", JSONObject().put("include_rows", "yes")).getBoolean("isError"))
	}

	@Test fun rowRecordingStopsWithTheIdleClient() {
		val t = tools
		ok("get_events", t = t)
		now += DatabaseTools.EVENTS_IDLE_MS
		t.expireIdleClient()
		assertFalse(engine.clientConnected)
		assertEquals(Triple(0, 0, 0), engine.rowCaptureCalls.last())
		ok("get_events", t = t)
		assertEquals("the next get_events turns it on again", DatabaseTools.EVENT_ROWS_PER_STATEMENT, engine.rowCaptureCalls.last().first)
		t.onServerStopped()
	}

	@Test fun getEventsDescribesWhatIsCapped() {
		val description = tools.tools().single { it.name == "get_events" }.description
		for (text in listOf(
			"first ${DatabaseTools.EVENT_ROWS_PER_STATEMENT} rows",
			"${DatabaseTools.EVENT_VALUE_BYTES} bytes",
			"${DatabaseTools.EVENT_ROW_BYTES / 1024} KiB",
			"room left in the row's ${DatabaseTools.EVENT_ROW_BYTES / 1024} KiB",
			"include_rows false",
			"the latest get_events call, from any client, sets it for all of them",
			"changes",
		)) {
			assertTrue(text, description.contains(text))
		}
	}

	@Test fun getEventsEncodesTheEventsDecodedFromTheFixture() {
		val bytes = checkNotNull(EventDecoder::class.java.getResourceAsStream("events.bin")).use { it.readBytes() }
		val decoded = EventDecoder.decode(bytes, bytes.size)
		assertTrue("the fixture has row events", decoded.any { it.kind == EventKind.ROW })
		assertTrue("and execution ids", decoded.any { it.kind == EventKind.ROW && it.executionId != null })
		assertTrue("and a change count", decoded.any { it.changes != null })
		// renumbered as the native buffer would number them, with each run's events keeping its STATEMENT's seq
		decoded.forEach { engine.addEvent(it) }
		val buffered = engine.readEvents(0, Int.MAX_VALUE).events
		val events = ok("get_events").getJSONArray("events")
		assertEquals(decoded.size, events.length())
		// a native STATEMENT's execution_id is its own seq: the new seq of each, by its seq in the fixture, and its connection
		val statementSeqs = HashMap<Long, Pair<Long, Long>>()
		var linked = 0
		decoded.forEachIndexed { i, e ->
			val json = events.getJSONObject(i)
			assertEquals(e.kind.name.lowercase(), json.getString("kind"))
			assertTrue("execution_id is always present", json.has("execution_id"))
			val executionId = if (json.isNull("execution_id")) null else json.getLong("execution_id")
			assertEquals(buffered[i].executionId, executionId)
			if (e.kind == EventKind.STATEMENT && e.executionId == e.seq) statementSeqs[e.seq] = json.getLong("seq") to e.connectionId
			if (e.kind == EventKind.ROW || e.kind == EventKind.PROFILE) {
				// the run's own STATEMENT, the one the fixture's id named, renumbered; null when it is not among the earlier events
				val named = e.executionId?.let { statementSeqs[it] }
				assertEquals("execution_id of $json, fixture id ${e.executionId}", named?.first, executionId)
				if (named != null) {
					assertEquals("and that statement ran on the same connection: $json", e.connectionId, named.second)
					linked++
				}
			}
			when (e.kind) {
				EventKind.ROW -> {
					val row = e.row!!
					assertEquals(row.columnCount, json.getInt("column_count"))
					assertEquals(DatabaseTools.storageClasses(row.values), json.getString("storage_classes"))
					val values = json.getJSONArray("values")
					assertEquals(row.values.size, values.length())
					row.values.forEachIndexed { c, v ->
						val got = values.get(c)
						when (v) {
							null -> assertTrue(values.isNull(c))
							is ByteArray -> assertEquals(DatabaseTools.hex(v), values.getJSONObject(c).getString("hex"))
							is Double -> assertEquals(DatabaseTools.encodeValue(v), (got as? Number)?.toDouble() ?: got)
							else -> assertEquals(DatabaseTools.encodeValue(v), if (got is Int) got.toLong() else got)
						}
					}
					val cut = json.getJSONArray("cut_values")
					assertEquals(row.cutIndexes.sorted(), (0 until cut.length()).map { cut.getInt(it) })
					val sizes = json.getJSONArray("cut_sizes")
					val wholeSizes = row.cutIndexes.sorted().map { row.cutSizes.getValue(it) }
					assertEquals(wholeSizes, (0 until sizes.length()).map { sizes.getInt(it) })
				}

				EventKind.PROFILE -> {
					assertEquals(e.rows, if (json.isNull("rows")) null else json.getLong("rows"))
					assertEquals(e.changes, if (json.isNull("changes")) null else json.getLong("changes"))
					assertEquals(e.rowsCut, json.getBoolean("rows_cut"))
					assertEquals(e.counters?.vmSteps, json.optJSONObject("counters")?.getLong("vm_steps"))
				}

				else -> {
					assertEquals(e.sql, json.getString("sql"))
				}
			}
		}
		assertTrue("row and profile events link to their statements", linked > 0)
	}

	@Test fun hexIsLowercaseAndCoversEveryByte() {
		assertEquals("00017f80ff", DatabaseTools.hex(byteArrayOf(0, 1, 127, -128, -1)))
		assertEquals("", DatabaseTools.hex(ByteArray(0)))
	}

	private fun kinds(r: JSONObject): List<String> {
		val events = r.getJSONArray("events")
		return (0 until events.length()).map { events.getJSONObject(it).getString("kind") }
	}

	private class FakeIdleScheduler : IdleScheduler {
		class Check(
			val task: Runnable,
		) {
			var done = false
		}

		val checks = mutableListOf<Check>()
		val pending get() = checks.filter { !it.done }

		override fun schedule(
			delayMs: Long,
			task: Runnable,
		): () -> Unit {
			val check = Check(task)
			checks += check
			return { check.done = true }
		}

		fun runPending() {
			val check = pending.single()
			check.done = true
			check.task.run()
		}
	}

	@Test fun onlyOneIdleCheckIsPendingAcrossExpireAndReconnectCycles() {
		val scheduler = FakeIdleScheduler()
		val t = DatabaseTools(engine, dir, { now }, scheduler)
		ok("get_events", t = t)
		assertEquals(1, scheduler.pending.size)
		repeat(3) { cycle ->
			// the check finds the client still connected and reschedules itself
			now += 15_000
			scheduler.runPending()
			assertTrue(engine.clientConnected)
			assertEquals("cycle $cycle: after the check rescheduled", 1, scheduler.pending.size)
			// a tool call expires the client, and get_events reconnects while a check is still pending
			now += 61_000
			ok("list_connections", t = t)
			assertFalse(engine.clientConnected)
			ok("get_events", t = t)
			assertTrue(engine.clientConnected)
			assertEquals("cycle $cycle: after the reconnect", 1, scheduler.pending.size)
		}
		now += 61_000
		scheduler.runPending() // expires the client and does not reschedule
		assertFalse(engine.clientConnected)
		assertEquals(0, scheduler.pending.size)
		ok("get_events", t = t)
		assertEquals(1, scheduler.pending.size)
		t.onServerStopped()
		assertEquals("stopping the server cancels the check", 0, scheduler.pending.size)
	}

	@Test fun aCheckThatWasRunningWhenTheServerStoppedDoesNotReschedule() {
		val scheduler = FakeIdleScheduler()
		val t = DatabaseTools(engine, dir, { now }, scheduler)
		ok("get_events", t = t)
		val running = scheduler.pending.single()
		t.onServerStopped()
		running.task.run()
		assertEquals(0, scheduler.pending.size)
	}

	@Test fun executeRunsOnAWritableConnectionApartFromTheReadOnlyOne() {
		engine.appConnections += conn(1, "/data/a.db")
		val ran = mutableListOf<Pair<String, List<Any?>>>()
		engine.executeAnswer = { _, sql, args ->
			ran += sql to args
			ExecuteResult(changes = 3, lastInsertRowid = null)
		}
		val t = tools
		ok("query", db().put("sql", "select 1"), t)
		val r = ok("execute", db().put("sql", "update t set a = ? where b = ?").put("args", JSONArray().put("x").put(2)), t)
		assertEquals(3, r.getInt("changes"))
		assertEquals(listOf("update t set a = ? where b = ?" to listOf<Any?>("x", 2L)), ran)
		ok("execute", db().put("sql", "delete from t"), t)
		ok("query", db().put("sql", "select 1"), t)
		// one of each, each kept: a read never runs on the writable connection
		assertEquals(listOf("/data/a.db" to false, "/data/a.db" to true), engine.openedServerConnections)
	}

	@Test fun executeBindsAnObjectByName() {
		engine.appConnections += conn(1, "/data/a.db")
		var got: List<Any?> = emptyList()
		engine.executeAnswer = { _, _, args ->
			got = args
			ExecuteResult(changes = 1, lastInsertRowid = null)
		}
		ok("execute", db().put("sql", "update t set a = :a where b = @b").put("args", JSONObject().put("a", "x").put("@b", 2)))
		assertEquals(mapOf("a" to "x", "@b" to 2L), engine.lastArgNames!!.zip(got).toMap())
		ok("execute", db().put("sql", "update t set a = ?").put("args", JSONArray().put(1)))
		assertEquals("an array binds by position", null, engine.lastArgNames)
		val schema =
			tools
				.tools()
				.single { it.name == "execute" }
				.inputSchema
				.getJSONObject("properties")
				.getJSONObject("args")
		assertEquals(listOf("array", "object"), schema.getJSONArray("type").let { a -> (0 until a.length()).map { a.getString(it) } })
	}

	@Test fun executeReturnsReturningRowsAsQueryDoes() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.executeAnswer = { _, _, _ ->
			ExecuteResult(
				changes = 50,
				lastInsertRowid = null,
				rows =
					QueryResult(
						listOf("id", "b"),
						listOf(listOf(1L, byteArrayOf(1)), listOf(2L, null)),
						1,
						true,
						setOf(1L),
						listOf("INTEGER", "BLOB"),
					),
			)
		}
		val r = ok("execute", db().put("sql", "update t set v = 1 returning id, b").put("max_rows", 2))
		assertEquals(50, r.getInt("changes"))
		assertEquals(listOf("id", "b"), r.getJSONArray("columns").let { a -> (0 until a.length()).map { a.getString(it) } })
		assertEquals("INTEGER", r.getJSONArray("column_types").getString(0))
		assertEquals(2, r.getInt("row_count"))
		assertEquals(
			"01",
			r
				.getJSONArray("rows")
				.getJSONArray(0)
				.getJSONObject(1)
				.getString("hex"),
		)
		assertEquals("ib", r.getJSONArray("storage_classes").getString(0))
		assertTrue(r.getBoolean("has_more"))
		assertEquals(1, r.getInt("truncated_cells"))
		assertEquals(0, r.getJSONArray("truncated_cell_indexes").getJSONArray(0).getInt(0))
		assertEquals(1, r.getJSONArray("truncated_cell_indexes").getJSONArray(0).getInt(1))
		assertFalse("no paging: running the write again would write again", r.has("offset") || r.has("next_offset"))
		assertEquals(2, engine.lastExecuteLimits!!.maxRows)
		assertEquals(DatabaseTools.MAX_TOTAL_BYTES, engine.lastExecuteLimits!!.maxTotalBytes)

		engine.executeAnswer = { _, _, _ -> ExecuteResult(changes = 1, lastInsertRowid = 9) }
		val plain = ok("execute", db().put("sql", "insert into t values (1)"))
		assertFalse("no RETURNING: no rows", plain.has("rows") || plain.has("columns"))
		assertEquals(DatabaseTools.DEFAULT_MAX_ROWS, engine.lastExecuteLimits!!.maxRows)
		assertTrue(runTool(tools, "execute", db().put("sql", "x").put("max_rows", 0)).getBoolean("isError"))
		assertTrue(runTool(tools, "execute", db().put("sql", "x").put("max_rows", DatabaseTools.MAX_ROWS + 1)).getBoolean("isError"))
	}

	@Test fun executeReportsChangesPastTwoToTheFiftyThirdAsAString() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.executeAnswer = { _, _, _ -> ExecuteResult(changes = 1L shl 60, lastInsertRowid = null) }
		assertEquals((1L shl 60).toString(), ok("execute", db().put("sql", "delete from t")).getString("changes"))
	}

	@Test fun executeReportsLastInsertRowidAsANumberOrNull() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.executeAnswer = { _, _, _ -> ExecuteResult(changes = 1, lastInsertRowid = 42) }
		val inserted = ok("execute", db().put("sql", "insert into t values (1)"))
		assertEquals(42, inserted.getInt("last_insert_rowid"))
		engine.executeAnswer = { _, _, _ -> ExecuteResult(changes = 1, lastInsertRowid = 1L shl 60) }
		assertEquals((1L shl 60).toString(), ok("execute", db().put("sql", "insert into t values (1)")).getString("last_insert_rowid"))
		engine.executeAnswer = { _, _, _ -> ExecuteResult(changes = 1, lastInsertRowid = null) }
		val updated = ok("execute", db().put("sql", "update t set a = 1"))
		assertTrue(updated.has("last_insert_rowid"))
		assertTrue(updated.isNull("last_insert_rowid"))
	}

	@Test fun executeErrorsCarryTheSqliteCode() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.executeAnswer = { _, _, _ -> throw DebugEngineException(DebugEngineException.SQLITE_AUTH, "not authorized") }
		val r = runTool(tools, "execute", db().put("sql", "begin"))
		assertTrue(r.getBoolean("isError"))
		assertEquals(23, r.getJSONObject("structuredContent").getInt("sqlite_code"))
	}

	@Test fun executeChecksItsArgumentsBeforeTheEngine() {
		engine.appConnections += conn(1, "/data/a.db")
		assertTrue(runTool(tools, "execute", db()).getBoolean("isError"))
		assertTrue(runTool(tools, "execute", db().put("sql", "x").put("args", "nope")).getBoolean("isError"))
		assertTrue(runTool(tools, "execute", db().put("sql", "x").put("args", JSONArray().put(JSONObject()))).getBoolean("isError"))
		assertEquals(0, engine.openAttempts)
	}

	@Test fun theWritableConnectionIsDroppedWhenTheAppRecreatesTheDatabaseAndClosedWhenTheServerStops() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		ok("execute", db().put("sql", "delete from t"), t)
		engine.appConnections.clear()
		engine.appConnections += conn(2, "/data/a.db")
		ok("execute", db().put("sql", "delete from t"), t)
		// execute also opens the read-only connection, to look for Room (ADFA-7299): one of each, twice
		assertEquals(listOf(false, true, false, true), engine.openedServerConnections.map { it.second })
		assertEquals(2, engine.closedServerConnections)
		t.onServerStopped()
		assertEquals(4, engine.closedServerConnections)
	}

	@Test fun executeDescribesWhatItRefusesItsTimeLimitAndThatTheAppIsNotTold() {
		val d = tools.tools().first { it.name == "execute" }.description
		for (text in listOf(
			"committed at once and cannot be undone",
			"BEGIN, COMMIT, ROLLBACK and SAVEPOINT are refused",
			"does not write is refused: use query",
			"Rows the statement returns (from RETURNING, or an EXPLAIN of a write) come back as query returns them",
			"truncated_cell_indexes lists each as [row, column]",
			"or paged (that would write again)",
			"A statement that fails returns no rows",
			"FAIL conflict resolution (OR FAIL, ON CONFLICT FAIL, RAISE(FAIL)) keeps the rows",
			"Rows written by triggers or foreign key actions may also be kept",
			"check the data before retrying a failed write",
			"stopped and rolled back after 1.5 s",
			"the omitted rows cannot be recovered from this result",
			"which it does not after a DELETE",
			"Limits are best effort: a write cut at the row or size limit is committed in full",
			"can leave it committed",
			"in every journal mode",
			"may stay stale",
			"Functions the app adds to its own connections",
		)) {
			assertTrue("$text: $d", d.contains(text))
		}
		assertFalse("omitted rows are not recoverable with query: $d", d.contains("read them with query"))
		assertTrue(
			tools
				.tools()
				.first { it.name == "query" }
				.description
				.contains("Writes are refused: use execute."),
		)
	}

	/** /data/room.db has room_master_table; /data/a.db does not. Records what execute ran. */
	private fun roomSetup(): MutableList<String> {
		engine.appConnections += listOf(conn(1, "/data/a.db"), conn(2, "/data/room.db"))
		engine.answer = { path, _, sql, _ ->
			seenSql += sql
			val room = path == "/data/room.db" && sql.contains("room_master_table")
			QueryResult(listOf("1"), if (room) listOf(listOf(1L)) else emptyList(), 0, false)
		}
		val ran = mutableListOf<String>()
		engine.executeAnswer = { path, sql, _ ->
			ran += "$path: $sql"
			ExecuteResult(changes = 1, lastInsertRowid = null)
		}
		return ran
	}

	@Test fun aRoomDatabaseRefusesTheFirstWriteWithAWarningAndRunsNothing() {
		val ran = roomSetup()
		// one instance for both calls: `tools` builds a new one, which would remember no acknowledgement
		val t = tools
		val r = runTool(t, "execute", db("/data/room.db").put("sql", "delete from note"))
		assertTrue(r.getBoolean("isError"))
		val text = r.getJSONArray("content").getJSONObject(0).getString("text")
		for (part in listOf("Nothing was run", "Room database", "stale data", "acknowledge_room true", "Tell the user")) {
			assertTrue("$part: $text", text.contains(part))
		}
		val details = r.getJSONObject("structuredContent")
		assertTrue(details.getBoolean("room"))
		assertEquals("acknowledge_room", details.getString("acknowledge_with"))
		assertTrue(ran.isEmpty())
		// it looked on the read-only connection, and opened no writable one
		assertEquals(listOf("/data/room.db" to false), engine.openedServerConnections)
		// asked again without the flag, it refuses again: the refusal recorded no acknowledgement
		assertTrue(runTool(t, "execute", db("/data/room.db").put("sql", "delete from note")).getBoolean("isError"))
		assertTrue(ran.isEmpty())
	}

	@Test fun anAcknowledgedRoomWriteRunsAndLaterWritesRunWithoutAsking() {
		val ran = roomSetup()
		val t = tools
		ok("execute", db("/data/room.db").put("sql", "delete from note where id = 1").put("acknowledge_room", true), t)
		ok("execute", db("/data/room.db").put("sql", "delete from note where id = 2"), t)
		ok("execute", db("/data/room.db").put("sql", "delete from note where id = 3").put("acknowledge_room", false), t)
		assertEquals(
			listOf(
				"/data/room.db: delete from note where id = 1",
				"/data/room.db: delete from note where id = 2",
				"/data/room.db: delete from note where id = 3",
			),
			ran,
		)
		// once acknowledged, the database is not looked at again
		assertEquals(1, seenSql.count { it.contains("room_master_table") })
	}

	@Test fun anAcknowledgementCoversOnlyItsOwnDatabaseAndOnlyThisServerProcess() {
		engine.appConnections += conn(3, "/data/room2.db")
		val ran = roomSetup()
		engine.answer = { _, _, sql, _ ->
			val room = sql.contains("room_master_table")
			QueryResult(listOf("1"), if (room) listOf(listOf(1L)) else emptyList(), 0, false)
		}
		val t = tools
		ok("execute", db("/data/room.db").put("sql", "delete from note").put("acknowledge_room", true), t)
		assertTrue(runTool(t, "execute", db("/data/room2.db").put("sql", "delete from note")).getBoolean("isError"))
		// a new DatabaseTools, as in a new app process, asks again
		assertTrue(runTool(tools, "execute", db("/data/room.db").put("sql", "delete from note")).getBoolean("isError"))
		assertEquals(listOf("/data/room.db: delete from note"), ran)
	}

	@Test fun aDatabaseWithoutRoomNeverAsks() {
		val ran = roomSetup()
		val t = tools
		ok("execute", db("/data/a.db").put("sql", "delete from t"), t)
		ok("execute", db("/data/a.db").put("sql", "delete from t").put("acknowledge_room", true), t)
		assertEquals(listOf("/data/a.db: delete from t", "/data/a.db: delete from t"), ran)
	}

	@Test fun acknowledgeRoomMustBeABooleanAndIsCheckedBeforeTheEngine() {
		roomSetup()
		val r = runTool(tools, "execute", db("/data/room.db").put("sql", "delete from note").put("acknowledge_room", "yes"))
		assertTrue(r.getBoolean("isError"))
		assertEquals(0, engine.openAttempts)
	}

	@Test fun executeDescribesTheRoomAcknowledgement() {
		val execute = tools.tools().first { it.name == "execute" }.describe()
		assertTrue(execute.getString("description").contains("room_master_table"))
		assertTrue(execute.getString("description").contains("acknowledge_room true"))
		val prop = execute.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("acknowledge_room")
		assertEquals("boolean", prop.getString("type"))
		assertFalse(
			execute
				.getJSONObject("inputSchema")
				.getJSONArray("required")
				.toString()
				.contains("acknowledge_room"),
		)
	}

	@Test fun stoppingTheServerClosesServerConnections() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		ok("get_stats", db(), t)
		ok("get_stats", db(), t)
		assertEquals(1, engine.openedServerConnections.size)
		t.onServerStopped()
		ok("get_stats", db(), t)
		assertEquals(2, engine.openedServerConnections.size)
	}

	private fun toolNamed(
		t: DatabaseTools,
		name: String,
	) = t.tools().first { it.name == name }

	/** Runs [block] on a thread; [result] holds what it returned or threw. */
	private class Running(
		block: () -> JSONObject,
	) {
		@Volatile var result: Any? = null
		val thread = Thread { result = runCatching(block).let { it.getOrNull() ?: it.exceptionOrNull() } }.also { it.start() }

		fun finishesWithin(ms: Long): Boolean {
			thread.join(ms)
			return !thread.isAlive
		}
	}

	/** Starts a query that waits on [FakeDebugEngine.queryGate] until interrupted or the gate opens. */
	private fun blockedQuery(
		t: DatabaseTools,
		cancel: McpCancel,
	): Running {
		engine.appConnections += conn(1, "/data/a.db")
		engine.queryGate = CountDownLatch(1)
		val running = Running { toolNamed(t, "query").run(db().put("sql", "slow"), null, cancel) }
		assertTrue("the query never reached the engine", engine.queriesWaiting.tryAcquire(5, TimeUnit.SECONDS))
		return running
	}

	@Test(timeout = 20_000)
	fun aCancelledQueryIsInterruptedAndTheNextCallDoesNotWaitForIt() {
		val t = tools
		val cancel = McpCancel()
		val gate: CountDownLatch
		val first = blockedQuery(t, cancel)
		gate = engine.queryGate!!
		engine.queryGate = null
		try {
			val next = Running { toolNamed(t, "query").run(db().put("sql", "select 1"), null, McpCancel()) }
			cancel.cancel("the client closed the connection")
			assertTrue("the cancelled query did not stop within 1 s", first.finishesWithin(1_000))
			assertTrue("the next query still waited after the cancel", next.finishesWithin(1_000))
			val e = first.result as McpToolError
			assertTrue(e.details.toString(), e.details!!.getBoolean("cancelled"))
			assertEquals(1, engine.interrupts.get())
			assertTrue(next.result.toString(), next.result is JSONObject)
		} finally {
			gate.countDown()
		}
	}

	@Test(timeout = 20_000)
	fun aCallWaitingForTheLockGivesUpWhenCancelledAndTheRunningOneIsNotInterrupted() {
		val t = tools
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		try {
			val cancel = McpCancel()
			val waiting = Running { toolNamed(t, "get_stats").run(db(), null, cancel) }
			val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (!waitsForTheLock(waiting.thread)) {
				assertTrue("the second call never waited", System.nanoTime() < giveUp)
				Thread.sleep(5)
			}
			cancel.cancel("the client closed the connection")
			assertTrue("the waiting call did not give up within 1 s", waiting.finishesWithin(1_000))
			assertTrue((waiting.result as McpToolError).details!!.getBoolean("cancelled"))
			assertEquals("the running query was not interrupted", 0, engine.interrupts.get())
			assertTrue(first.thread.isAlive)
		} finally {
			gate.countDown()
		}
		assertTrue(first.finishesWithin(5_000))
		assertTrue(first.result.toString(), first.result is JSONObject)
	}

	@Test(timeout = 20_000)
	fun aThreadInterruptWhileWaitingForTheLockIsACancelAndKeepsTheInterruptFlag() {
		engine.appConnections += conn(1, "/data/a.db")
		val t = tools
		// Thread.join below makes these writes visible here; @Volatile does not apply to locals.
		var result: Any? = null
		var flagKept = false
		val thread =
			Thread {
				Thread.currentThread().interrupt()
				result =
					runCatching { toolNamed(t, "get_stats").run(db(), null, McpCancel()) }.let { it.getOrNull() ?: it.exceptionOrNull() }
				flagKept = Thread.currentThread().isInterrupted
			}
		thread.start()
		thread.join(5_000)
		assertFalse("the call did not end", thread.isAlive)
		val e = result
		assertTrue("expected a cancel, got $e", e is McpToolError)
		assertTrue((e as McpToolError).details.toString(), e.details!!.getBoolean("cancelled"))
		assertTrue("the interrupt flag was dropped", flagKept)
	}

	@Test(timeout = 20_000)
	fun aThreadInterruptWhileWaitingForTheLockIsACancelThatLogsItsWaitAndKeepsTheInterruptFlag() {
		val time = AtomicLong(now)
		val lines = mutableListOf<String>()
		val t = DatabaseTools(engine, dir, time::get, log = { synchronized(lines) { lines += it } })
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		// Thread.join below makes these writes visible here; @Volatile does not apply to locals.
		var result: Any? = null
		var flagKept = false
		val thread =
			Thread {
				result =
					runCatching { toolNamed(t, "get_stats").run(db(), null, McpCancel()) }.let { it.getOrNull() ?: it.exceptionOrNull() }
				flagKept = Thread.currentThread().isInterrupted
			}
		try {
			thread.start()
			val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (!waitsForTheLock(thread)) {
				assertTrue("the second call never waited", System.nanoTime() < giveUp)
				Thread.sleep(5)
			}
			time.addAndGet(5_000)
			thread.interrupt()
			thread.join(1_000)
			assertFalse("the waiting call did not give up within 1 s", thread.isAlive)
		} finally {
			gate.countDown()
		}
		assertTrue(first.finishesWithin(5_000))
		val e = result
		assertTrue("expected a cancel, got $e", e is McpToolError)
		assertTrue((e as McpToolError).details.toString(), e.details!!.getBoolean("cancelled"))
		assertTrue("the interrupt flag was dropped", flagKept)
		val line = synchronized(lines) { lines.first { it.startsWith("get_stats") } }
		assertTrue(line, line.startsWith("get_stats: waited 5000 ms for the lock") && line.endsWith(", cancelled"))
	}

	@Test(timeout = 20_000)
	fun theToolsThatRunNoSqlAnswerWhileAQueryRuns() {
		val t = tools
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		try {
			for (name in listOf("list_databases", "list_connections", "get_events")) {
				val r = Running { toolNamed(t, name).run(JSONObject(), null, McpCancel()) }
				assertTrue("$name waited for the running query", r.finishesWithin(1_000))
				assertTrue("$name: ${r.result}", r.result is JSONObject)
			}
			assertTrue(engine.clientConnected)
		} finally {
			gate.countDown()
		}
		assertTrue(first.finishesWithin(5_000))
	}

	@Test fun eachCallIsLoggedWithItsNameTimingsAndOutcomeButNotItsSqlOrArguments() {
		engine.appConnections += conn(1, "/data/a.db")
		val lines = mutableListOf<String>()
		val t = DatabaseTools(engine, dir, { now }, log = { lines += it })
		ok("query", db().put("sql", "SELECT secret_column FROM t WHERE x = ?").put("args", JSONArray().put("hunter2")), t)
		runTool(t, "query", db("/data/nope.db").put("sql", "SELECT secret_column"))
		assertEquals(2, lines.size)
		assertTrue(lines[0], lines[0].startsWith("query: waited 0 ms for the lock, ran 0 ms, ok"))
		assertTrue(lines[1], lines[1].endsWith(", error"))
		for (l in lines) assertFalse(l, l.contains("secret") || l.contains("hunter2") || l.contains("nope"))
	}

	@Test(timeout = 20_000)
	fun stoppingTheServerInterruptsARunningQueryInsteadOfWaitingForIt() {
		val t = tools
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		try {
			val stop = Thread { t.onServerStopped() }.also { it.start() }
			stop.join(1_000)
			assertFalse("onServerStopped waited for the query", stop.isAlive)
			assertTrue(first.finishesWithin(1_000))
			assertEquals(1, engine.interrupts.get())
			val e = first.result as McpToolError
			assertTrue("reported as the server stopping, not a time limit: ${e.details}", e.details!!.optBoolean("server_stopping"))
		} finally {
			gate.countDown()
		}
	}

	/** [engine], running [hook] when a server connection is opened: inside the lock, before the query starts. */
	private fun onOpen(hook: () -> Unit) =
		object : DebugEngine by engine {
			override fun openServerConnection(
				path: String,
				writable: Boolean,
			): ServerConnection {
				hook()
				return engine.openServerConnection(path, writable)
			}
		}

	@Test(timeout = 20_000)
	fun aCancelThatComesAfterTheLockButBeforeTheQueryRegistersItsInterruptIsNotLost() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.queryGate = CountDownLatch(1)
		val cancel = McpCancel()
		val t = DatabaseTools(onOpen { cancel.cancel("the client closed the connection") }, dir, { now })
		val gate = engine.queryGate!!
		try {
			val r = Running { toolNamed(t, "query").run(db().put("sql", "slow"), null, cancel) }
			assertTrue("a cancel before the query started was lost: the query ran", r.finishesWithin(1_000))
			assertTrue((r.result as McpToolError).details!!.getBoolean("cancelled"))
		} finally {
			gate.countDown()
		}
	}

	/** Runs [name] with a cancel that fires as the engine starts the first query whose SQL is [at] (any query when null). */
	private fun cancelledAt(
		name: String,
		args: JSONObject,
		at: String?,
	): Any? {
		val cancel = McpCancel()
		engine.beforeQuery = { if (at == null || engine.queries.last().first == at) cancel.cancel("the client closed the connection") }
		try {
			return runCatching { toolNamed(tools, name).run(args, null, cancel) }.let { it.getOrNull() ?: it.exceptionOrNull() }
		} finally {
			engine.beforeQuery = null
		}
	}

	/** Reverting endsCall in get_stats' dbinfo part: the cancel became dbinfo_unavailable and the call went on as ok. */
	@Test fun aCancelDuringGetStatsDbinfoEndsTheCall() {
		engine.appConnections += conn(1, "/data/a.db")
		val e = cancelledAt("get_stats", db(), "PRAGMA schema_version")
		assertTrue("expected a cancel, got $e", e is McpToolError)
		assertTrue((e as McpToolError).details.toString(), e.details!!.getBoolean("cancelled"))
	}

	/** Reverting endsCall at get_stats' page-1 read: the cancel became header_unavailable and the call went on as ok. */
	@Test fun aCancelDuringGetStatsPageOneReadEndsTheCall() {
		engine.appConnections += conn(1, "/data/a.db")
		val e = cancelledAt("get_stats", db(), "SELECT data FROM sqlite_dbpage WHERE pgno = 1")
		assertTrue("expected a cancel, got $e", e is McpToolError)
		assertTrue((e as McpToolError).details.toString(), e.details!!.getBoolean("cancelled"))
	}

	/** Reverting endsCall in get_template_variables: each database's cancel became an entry of errors, and the call ok. */
	@Test fun aCancelDuringGetTemplateVariablesEndsTheCall() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.appConnections += conn(2, "/data/b.db")
		val e = cancelledAt("get_template_variables", JSONObject(), null)
		assertTrue("expected a cancel, got $e", e is McpToolError)
		assertTrue((e as McpToolError).details.toString(), e.details!!.getBoolean("cancelled"))
	}

	@Test(timeout = 20_000)
	fun aCancelThatComesAsTheQueryStartsIsKeptByTheEngineAndNotLeftForTheNextQuery() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.queryGate = CountDownLatch(1)
		val gate = engine.queryGate!!
		val cancel = McpCancel()
		engine.beforeQuery = { cancel.cancel("the client closed the connection") }
		val t = tools
		try {
			val r = Running { toolNamed(t, "query").run(db().put("sql", "slow"), null, cancel) }
			assertTrue("a cancel just before the engine's query was lost: the query ran", r.finishesWithin(1_000))
			assertTrue((r.result as McpToolError).details!!.getBoolean("cancelled"))
		} finally {
			gate.countDown()
		}
		engine.beforeQuery = null
		engine.queryGate = null
		assertTrue("the next query on the connection ran", ok("query", db().put("sql", "select 1"), t).has("rows"))
	}

	@Test(timeout = 20_000)
	fun aStopThatComesBeforeTheQueryStartsStopsItInsteadOfWaitingForIt() {
		engine.appConnections += conn(1, "/data/a.db")
		engine.queryGate = CountDownLatch(1)
		val gate = engine.queryGate!!
		var stop: Thread? = null
		lateinit var t: DatabaseTools
		t =
			DatabaseTools(
				onOpen {
					// The stop begins while this call holds the lock and has not started its query.
					stop = Thread { t.onServerStopped() }.also { it.start() }
					val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
					while (!waitsForTheLock(stop!!)) {
						assertTrue("the stop never waited for the lock", System.nanoTime() < giveUp)
						Thread.sleep(5)
					}
				},
				dir,
				{ now },
			)
		try {
			val r = Running { toolNamed(t, "query").run(db().put("sql", "slow"), null, McpCancel()) }
			assertTrue("the query started although the server was stopping", r.finishesWithin(1_000))
			assertTrue(r.result.toString(), (r.result as McpToolError).details!!.optBoolean("server_stopping"))
			stop!!.join(1_000)
			assertFalse(stop!!.isAlive)
		} finally {
			gate.countDown()
		}
	}

	@Test(timeout = 20_000)
	fun aCallCancelledWhileWaitingForTheLockLogsItsWait() {
		val time = AtomicLong(now)
		val lines = mutableListOf<String>()
		val t = DatabaseTools(engine, dir, time::get, log = { synchronized(lines) { lines += it } })
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		try {
			val cancel = McpCancel()
			val waiting = Running { toolNamed(t, "get_stats").run(db(), null, cancel) }
			val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (!waitsForTheLock(waiting.thread)) {
				assertTrue("the second call never waited", System.nanoTime() < giveUp)
				Thread.sleep(5)
			}
			time.addAndGet(5_000)
			cancel.cancel("the client closed the connection")
			assertTrue(waiting.finishesWithin(1_000))
		} finally {
			gate.countDown()
		}
		assertTrue(first.finishesWithin(5_000))
		val line = synchronized(lines) { lines.first { it.startsWith("get_stats") } }
		assertTrue(line, line.startsWith("get_stats: waited 5000 ms for the lock") && line.endsWith(", cancelled"))
	}

	@Test fun getStatsEndsWhenCancelledDuringATableCountInsteadOfReportingItAsTheCount() {
		engine.appConnections += conn(1, "/data/a.db")
		val cancel = McpCancel()
		engine.answer = { _, _, sql, _ ->
			when {
				sql.startsWith("SELECT name FROM sqlite_master") -> {
					QueryResult(listOf("name"), listOf(listOf("t")), 0, false)
				}

				sql.startsWith("SELECT COUNT(*)") -> {
					cancel.cancel("the client closed the connection")
					throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query was cancelled")
				}

				else -> {
					QueryResult(listOf("x"), listOf(listOf(1L)), 0, false)
				}
			}
		}
		val outcome = runCatching { toolNamed(tools, "get_stats").run(db(), null, cancel) }
		val e = outcome.exceptionOrNull()
		assertTrue("a cancelled get_stats returned ${outcome.getOrNull()}", e is McpToolError && e.details!!.getBoolean("cancelled"))
	}

	@Test fun aStoppedQueryIsLoggedAsServerStopping() {
		val lines = mutableListOf<String>()
		val t = DatabaseTools(engine, dir, { now }, log = { synchronized(lines) { lines += it } })
		val first = blockedQuery(t, McpCancel())
		val gate = engine.queryGate!!
		try {
			t.onServerStopped()
			assertTrue(first.finishesWithin(1_000))
		} finally {
			gate.countDown()
		}
		assertTrue(lines.toString(), synchronized(lines) { lines.single() }.endsWith(", server stopping"))
	}
}
