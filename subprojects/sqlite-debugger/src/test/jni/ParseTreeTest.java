import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.appdevforall.sqlitedebugger.engine.DebugEngineException;
import org.appdevforall.sqlitedebugger.engine.NativeBridge;

/**
 * NativeBridge.parseTree (ADFA-7867) with parameterColumns and explainStatement (ADFA-7872). With the argument "none", against a SQLite without them; else against ../sqlite-android's.
 */
public class ParseTreeTest {
	static int failures, checks;

	public static void main(String[] a) throws Exception {
		System.loadLibrary("sqlite3x");
		System.loadLibrary("sqlitedbg");
		System.loadLibrary("hosthelper");
		check(NativeBridge.install() == 0, "install");
		String path = Files.createTempDirectory("parsetree").resolve("app.db").toString();
		long app = Helper.open(path);
		check(Helper.exec(app, "CREATE TABLE t(id INTEGER PRIMARY KEY, s TEXT); INSERT INTO t VALUES(1, 'one')") == 0, "schema");
		long srv = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), false);

		if (a.length > 0) {
			String e = error(srv, "SELECT 1", 65536);
			check(e.contains("has no parse tree printer"), "a SQLite without the printer: " + e);
			try {
				tree(app, "SELECT 1", 65536);
				check(false, "a statement's tree without the printer");
			} catch (DebugEngineException missing) {
				check(missing.getMessage().contains("has no parse tree printer"), "a statement's tree without the printer: " + missing.getMessage());
			}
			check(NativeBridge.parameterColumns(app, "SELECT * FROM t WHERE id = ?", 1) == null, "a SQLite that cannot tell the columns");
		} else {
			holds(srv, "SELECT s FROM t WHERE id > ? AND s = 'h\u00e9llo \ud83d\ude00'", "SELECT", "ID \"s\"", "AND", "VARIABLE(?,1)",
					"h\u00e9llo \ud83d\ude00");
			columns(app, "SELECT * FROM t WHERE id = ? LIMIT ?", 2, "t", "id", null, null);
			columns(app, "SELECT * FROM (SELECT s AS \u00e9 FROM t) WHERE \u00e9 = ?", 1, null, "\u00e9");
			// fewer than it has, and more
			columns(app, "INSERT INTO t VALUES(?, ?)", 1, "t", "id");
			columns(app, "INSERT INTO t VALUES(?, 'two')", 2, "t", "id", null, null);
			// an error is the app's to get
			columns(app, "SELECT nope FROM t WHERE id = ?", 1, null, null);
			columns(app, "SELECT FROM ?", 1, null, null);
			// also with the authorizer that tableAccess leaves on the connection
			NativeBridge.tableAccess(app, "SELECT 1");
			columns(app, "UPDATE t SET s = ?2 WHERE id = ?1", 2, "t", "id", "t", "s");
			// writes: prepared on the read-only connection, never run
			holds(srv, "INSERT INTO t(s) VALUES(:v)", "INSERT", "VARIABLE(:v,1)");
			holds(srv, "UPDATE t SET s = 'x' WHERE id = 1", "UPDATE", "SET");
			holds(srv, "DELETE FROM t;", "DELETE");
			// the read-only rules are back after a tree and after a failed one
			String[] before = {"DELETE FROM t", "DELETE FROM nope"};
			for (String sql : before) {
				error(srv, sql, 65536);
				try {
					NativeBridge.query(srv, "DELETE FROM t", new Object[0], null, 0, 10, 100, 100, 1000, Long.MAX_VALUE / 2);
					check(false, "a write in query was accepted after the tree of " + sql);
				} catch (DebugEngineException e) {
					check(e.sqliteCode == 23, "a write in query is refused by the authorizer after the tree of " + sql + ": " + e.getMessage());
				}
			}
			Object[] r = NativeBridge.query(srv, "SELECT count(*), max(s) FROM t", new Object[0], null, 0, 10, 100, 100, 1000,
					Long.MAX_VALUE / 2);
			Object[] row = (Object[]) ((java.util.List<?>) r[1]).get(0);
			check(row[0].equals(1L) && row[1].equals("one"), "no write was run: " + row[0] + ", " + row[1]);

			messages(app, srv);
			arrayInMemory(app);
			editArrayInMemory();
			guest();
			statementTrees(app, srv);
			statementPlans(app, srv);
			check(NativeBridge.parseTree(srv, "PRAGMA user_version", 65536) == null, "a PRAGMA has no tree");
			String e = error(srv, "SELECT nope FROM t", 65536);
			check(e.equals("1 no such column: nope"), "a name that does not exist: " + e);
			e = error(srv, "SELECT 1; SELECT 2", 65536);
			check(e.contains("more than one statement"), "two statements: " + e);
			e = error(srv, "BEGIN", 65536);
			check(e.startsWith("23 "), "BEGIN is refused: " + e);
			// on this thread, whose stack a printer without a depth limit would use up
			String[] ids = new String[3000];
			for (int i = 0; i < ids.length; i++)
				ids[i] = "id = " + i;
			e = error(srv, "SELECT s FROM t WHERE " + String.join(" OR ", ids), 65536);
			check(e.startsWith("18 "), "a chain of 3,000 ORs: " + e);
			e = error(srv, "SELECT s, id FROM t", 50);
			check(e.equals("18 the parse tree is too long or too deep to print"), "a tree over the limit: " + e);
		}
		NativeBridge.close(srv);
		Helper.close(app);
		System.out.println("parse tree: " + checks + " checks, " + failures + " failures");
		if (failures > 0)
			System.exit(1);
	}

	/** As StatementArrayQuery does it, also while the app's database is locked. */
	static void arrayInMemory(long app) throws DebugEngineException {
		check(Helper.exec(app, "BEGIN EXCLUSIVE") == 0, "begin");
		int connections = ((String[]) NativeBridge.connections()[1]).length;
		long h = NativeBridge.openServer(":memory:".getBytes(StandardCharsets.UTF_8), true);
		check(((String[]) NativeBridge.connections()[1]).length == connections, "it is not one of the app's connections");
		long later = System.currentTimeMillis() + 50_000;
		NativeBridge.execute(h, "CREATE TABLE array(array_index INTEGER PRIMARY KEY, \"a\", \"b\")", new Object[0], null, 1, 0, 0, 1, later);
		int rows = 666;
		Object[] values = new Object[rows * 3];
		for (int i = 0; i < rows; i++) {
			values[i * 3] = (long) i;
			values[i * 3 + 1] = i == 1 ? null : i == 2 ? "5" : i == 3 ? (Object) 0.5 : (Object) 5L;
			values[i * 3 + 2] = new byte[]{(byte) i};
		}
		String insert = "INSERT INTO array VALUES(?,?,?)" + String.join("", java.util.Collections.nCopies(rows - 1, ",(?,?,?)"));
		NativeBridge.execute(h, insert, values, null, 1, 0, 0, 1, later);
		Object[] r = NativeBridge.query(h, "SELECT count(*), sum(a = 5), group_concat(DISTINCT typeof(a)), typeof(b) FROM array", new Object[0], null, 0, 10,
				100, 100, 1000, later);
		Object[] row = (Object[]) ((java.util.List<?>) r[1]).get(0);
		check(row[0].equals((long) rows) && row[1].equals(rows - 3L), "the rows, and text that is no number: " + row[0] + ", " + row[1]);
		check(row[2].equals("integer,null,text,real") && row[3].equals("blob"), "the types: " + row[2] + ", " + row[3]);
		for (String sql : new String[]{"ATTACH 'x.db' AS x", "SELECT * FROM t"}) {
			try {
				NativeBridge.query(h, sql, new Object[0], null, 0, 10, 100, 100, 1000, later);
				check(false, "was accepted: " + sql);
			} catch (DebugEngineException e) {
				check(true, "");
			}
		}
		// BreakpointTools tells a write by this
		r = NativeBridge.query(h, "DELETE FROM array", new Object[0], null, 0, 10, 100, 100, 1000, later);
		check(((String[]) r[0]).length == 0, "a write has no columns");
		NativeBridge.close(h);
		h = NativeBridge.openServer(":memory:".getBytes(StandardCharsets.UTF_8), true);
		r = NativeBridge.query(h, "SELECT count(*) FROM sqlite_master", new Object[0], null, 0, 10, 100, 100, 1000, later);
		check(((Object[]) ((java.util.List<?>) r[1]).get(0))[0].equals(0L), "the next one is empty");
		NativeBridge.close(h);
		check(Helper.exec(app, "ROLLBACK") == 0, "rollback");
	}

	static Object cell(Object[] result) {
		return ((Object[]) ((java.util.List<?>) result[1]).get(0))[0];
	}

	static void check(boolean ok, String what) {
		checks++;
		if (ok)
			return;
		failures++;
		System.out.println("FAIL " + what);
	}

	static void columns(long app, String sql, int count, String... want) throws DebugEngineException {
		String[] got = NativeBridge.parameterColumns(app, sql, count);
		check(Arrays.equals(got, want), "the columns of " + sql + ": " + Arrays.toString(got));
	}

	static void editArray(String edits, String expected) throws DebugEngineException {
		long later = System.currentTimeMillis() + 50_000;
		long h = NativeBridge.openServer(":memory:".getBytes(StandardCharsets.UTF_8), true);
		try {
			NativeBridge.execute(h, "CREATE TABLE array(array_index, \"v\")", new Object[0], null, 1, 0, 0, 1, later);
			NativeBridge.execute(h, "INSERT INTO array VALUES(?,?),(?,?),(?,?)", new Object[]{5L, "a", 6L, "b", 7L, "c"}, null, 1, 0, 0, 1, later);
			NativeBridge.execute(h, "CREATE TABLE deleted_rows(id)", new Object[0], null, 1, 0, 0, 1, later);
			NativeBridge.execute(h, "CREATE TRIGGER on_delete AFTER DELETE ON array BEGIN INSERT INTO deleted_rows VALUES(old.rowid); END", new Object[0], null, 1,
					0, 0, 1, later);
			for (String sql : edits.split("\\|"))
				NativeBridge.execute(h, sql, new Object[0], null, 1, 0, 0, 1, later);
			Object[] r = NativeBridge.query(h,
					"SELECT CASE WHEN rowid BETWEEN 1 AND 3 AND rowid NOT IN (SELECT id FROM deleted_rows) THEN rowid ELSE 0 END, \"v\" FROM array"
							+ " ORDER BY array_index IS NULL, array_index, rowid",
					new Object[0], null, 0, 10, 100, 100, 1000, later);
			StringBuilder got = new StringBuilder();
			for (Object row : (java.util.List<?>) r[1])
				got.append(' ').append(((Object[]) row)[0]).append(((Object[]) row)[1]);
			check(got.toString().trim().equals(expected), edits + ": " + got);
		} finally {
			NativeBridge.close(h);
		}
	}

	/** As StatementArrayEditor does it. */
	static void editArrayInMemory() throws DebugEngineException {
		// The first two items are a and b, and 3 is c; 0 is a new row
		editArray("UPDATE array SET v = NULL WHERE v > 'a'", "1a 2null 3null");
		editArray("UPDATE array SET array_index = -array_index", "3c 2b 1a");
		editArray("DELETE FROM array", "");
		editArray("DELETE FROM array WHERE v = 'c'; ", "1a 2b");
		editArray("INSERT INTO array SELECT * FROM array WHERE v = 'a'", "1a 0a 2b 3c");
		editArray("INSERT INTO array(v) VALUES('x'), ('y')", "1a 2b 3c 0x 0y");
		editArray("INSERT INTO array VALUES(5.5, 'x')", "1a 0x 2b 3c");
		// Its row takes the rowid of the last item
		editArray("DELETE FROM array WHERE v = 'c'|INSERT INTO array VALUES(1, 'x')", "0x 1a 2b");
		String[] refused = {"SELECT * FROM array", "DROP TABLE array", "ATTACH 'x.db' AS x", "UPDATE t SET s = 1"};
		for (String sql : refused) {
			try {
				editArray(sql, "an error");
			} catch (DebugEngineException e) {
				check(true, "");
			}
		}
	}

	/** The error of sql's tree, as "code message", or "none". */
	static String error(long h, String sql, int max) {
		try {
			NativeBridge.parseTree(h, sql, max);
			return "none";
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	/** The user's SQL in a transaction of the app's that is not saved yet. */
	static void guest() throws Exception {
		long never = Long.MAX_VALUE / 2;
		String path = Files.createTempDirectory("guest").resolve("app.db").toString();
		long app = Helper.open(path);
		check(Helper.exec(app, "CREATE TABLE g(id INTEGER PRIMARY KEY, s UNIQUE)") == 0, "guest: schema");
		NativeBridge.trackChanges(app, true);
		check(Helper.exec(app, "BEGIN IMMEDIATE; INSERT INTO g VALUES(7, 'a'), (8, 'b'), (9, 'c')") == 0, "guest: the app's rows");
		String own = "SELECT changes() || ' ' || last_insert_rowid()";
		Object[] none = new Object[0];
		Object[] r = guest(app, "SELECT count(*) FROM changed_rows WHERE table_name = ?", new Object[]{"g"}, never, false);
		check(cell(r).equals(3L) && ((long[]) r[4])[0] == 0 && ((long[]) r[4])[2] == 0, "guest: the changed rows");
		r = guest(app, "UPDATE g SET s = ? WHERE id > 7 RETURNING id", new Object[]{null}, never, true);
		check(((long[]) r[4])[0] == 2 && ((long[]) r[4])[1] == Long.MIN_VALUE && cell(r).equals(8L), "guest: an UPDATE's counts and rows");
		r = guest(app, "INSERT INTO g VALUES(20, 'z')", none, never, true);
		check(((long[]) r[4])[0] == 1 && ((long[]) r[4])[1] == 20, "guest: an INSERT's counts");
		check(cell(guest(app, own, none, never, false)).equals("3 " + Long.MIN_VALUE), "guest: changes() stays the app's");
		check(Helper.exec(app, "CREATE TEMP TABLE own AS " + own) == 0, "guest: the app asks");
		check(cell(guest(app, "SELECT * FROM own", none, never, false)).equals("3 9"), "guest: the app's counts are as it left them: "
				+ cell(guest(app, "SELECT * FROM own", none, never, false)));

		check(guestError(app, "DELETE FROM g", never, false).startsWith("23 "), "guest: a query cannot write");
		check(guestError(app, "SELECT 1", never, true).contains("only an INSERT"), "guest: a write cannot read");
		check(guestError(app, "WITH w AS (SELECT 1) SELECT * FROM w", never, true).contains("does not write"), "guest: nor WITH");
		check(guestError(app, "DELETE FROM g; SELECT 1", never, true).contains("more than one"), "guest: one statement");
		check(guestError(app, "INSERT INTO g VALUES(21, 'z')", never, true).startsWith("2067 ")
				|| guestError(app, "INSERT INTO g VALUES(21, 'z')", never, true).startsWith("19 "),
				"guest: a constraint: "
						+ guestError(app, "INSERT INTO g VALUES(21, 'z')", never, true));
		check(guestError(app, "SELECT 1", 1, false).startsWith("9 "), "guest: too late to start");
		check(NativeBridge.transaction(app) == 7, "guest: the transaction is still open");

		String endless = "WITH n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT max(i) FROM n";
		check(guestError(app, endless, System.currentTimeMillis() + 100, false).contains("time limit"), "guest: a query's time limit");
		Thread cancel = new Thread(() -> {
			while (!NativeBridge.interrupt(app))
				Thread.yield();
		});
		cancel.start();
		check(guestError(app, endless, never, false).startsWith("9 "), "guest: a cancelled query");
		cancel.join();
		check(NativeBridge.transaction(app) == 7, "guest: a stopped query leaves the transaction");
		check(Helper.exec(app, "COMMIT") == 0, "guest: the app commits");
		check(guestError(app, "DELETE FROM g", never, true).contains("no transaction"), "guest: no write without a transaction");
		check(Helper.exec(app, "BEGIN IMMEDIATE") == 0, "guest: another transaction");
		check(cell(guest(app, "SELECT count(*) FROM g WHERE s IS NULL", none, never, false)).equals(2L), "guest: what was saved");
		String writes = "WITH n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) INSERT INTO g(s) SELECT NULL FROM n";
		check(guestError(app, writes, System.currentTimeMillis() + 100, true).contains("time limit"), "guest: a write's time limit");
		check(NativeBridge.transaction(app) == 0, "guest: which ends the transaction");
		NativeBridge.abortTransaction(app);
		check(NativeBridge.transaction(app) == 1, "guest: and leaves an empty one for the app");
		check(Helper.exec(app, "ROLLBACK") == 0, "guest: which it ends");
		check(Helper.close(app) == 0, "guest: close");
	}

	/** The plan is made there too, and leaves nothing behind that the app or get_events could see. */
	static Object[] guest(long app, String sql, Object[] args, long deadline, boolean writes) throws DebugEngineException {
		return NativeBridge.runAsGuest(app, sql, sql.getBytes(StandardCharsets.UTF_8), args, null, 0, 10, 100, 100, 1000, deadline, writes);
	}

	static String guestError(long app, String sql, long deadline, boolean writes) {
		try {
			guest(app, sql, new Object[0], deadline, writes);
			return "none";
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	/** Whether condition is true on the app's connection: json() of an x is an error, which 1 / 0 is not. */
	static boolean holds(long app, String condition) {
		return Helper.exec(app, "SELECT json(iif(" + condition + ", '1', 'x'))") == 0;
	}

	static void holds(long h, String sql, String... words) throws DebugEngineException {
		String tree = NativeBridge.parseTree(h, sql, 65536);
		for (String w : words)
			check(tree != null && tree.contains(w), "no " + w + " in the tree of " + sql + ": " + tree);
	}

	/** The number of events made so far. */
	static long lastEvent() {
		byte[] buf = new byte[1 << 20];
		long[] out = new long[4];
		NativeBridge.readEvents(0, buf, out);
		java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
		long seq = 0;
		for (int at = 0; at < out[2]; at += b.getInt(at))
			seq = b.getLong(at + 8);
		return seq;
	}

	/** What SQLite logs for the app is logged and kept for its thread; what it logs for the debugger is neither. */
	static void messages(long app, long srv) throws Exception {
		java.nio.file.Path log = java.nio.file.Paths.get(System.getenv("SQLITE_LOG"));
		Files.write(log, new byte[0]);
		error(srv, "SELECT FROM", 65536);
		try {
			NativeBridge.runAsGuest(app, "SELECT nope", "SELECT nope".getBytes(StandardCharsets.UTF_8), new Object[0], null, 0, 1, 9, 9, 99, Long.MAX_VALUE / 2,
					false);
			check(false, "a name that does not exist was accepted");
		} catch (DebugEngineException e) {
			check(e.getMessage().contains("nope"), "the debugger gets the error: " + e.getMessage());
		}
		for (boolean expression : new boolean[]{true, false}) {
			try {
				if (expression)
					NativeBridge.evaluate(app, "SELECT nope", new Object[0]);
				else
					NativeBridge.query(srv, "SELECT FROM", new Object[0], null, 0, 1, 9, 9, 99, Long.MAX_VALUE / 2);
				check(false, "a mistake was accepted");
			} catch (DebugEngineException e) {
				check(true, "");
			}
		}
		try {
			NativeBridge.tableAccess(app, "SELECT FROM");
		} catch (DebugEngineException e) {
			check(true, "either is fine: only the log matters");
		}
		check(Files.size(log) == 0, "the app's log has nothing of it: " + Files.readAllLines(log));
		Helper.exec(app, "SELECT early");
		check(NativeBridge.takeMessages() == null, "none are kept before it is asked for");
		NativeBridge.keepMessages(true);
		error(srv, "SELECT FROM", 65536);
		check(NativeBridge.takeMessages() == null, "the debugger's are not kept");
		Helper.exec(app, "SELECT \u00e9");
		Thread other = new Thread(() -> check(NativeBridge.takeMessages() == null, "another thread has none"));
		other.start();
		other.join();
		String[] kept = NativeBridge.takeMessages();
		check(kept != null && kept.length == 1 && kept[0].startsWith("(1) no such column: \u00e9"), "the app's: " + Arrays.toString(kept));
		check(NativeBridge.takeMessages() == null, "once");
		for (int i = 0; i < 20; i++)
			Helper.exec(app, "SELECT x" + i);
		kept = NativeBridge.takeMessages();
		check(kept != null && kept.length == 8 && kept[0].contains(" x12 ") && kept[7].contains(" x19 "), "the last ones, in order: " + Arrays.toString(kept));
		Helper.exec(app, "SELECT late");
		NativeBridge.keepMessages(false);
		NativeBridge.keepMessages(true);
		check(NativeBridge.takeMessages() == null, "none from before");
		NativeBridge.keepMessages(false);
		check(Files.readAllLines(log).size() == 23, "the app's are all logged: " + Files.readAllLines(log).size());
	}

	/** Checks that the plan of sql starts with first, or is empty without it. */
	static void plan(long app, String sql, String... first) throws DebugEngineException {
		String[] r = tree(app, sql, 65536);
		check(r[0] != null && r[1] == null, "no tree or an error for " + sql + ": " + r[1]);
		check(first.length == 0 ? r.length == 2 : r.length > 4 && r[4].equals(first[0]), "the plan of " + sql + ": " + String.join(", ", r));
	}

	static void statementPlans(long app, long srv) throws DebugEngineException {
		check(Helper.exec(app, "CREATE TABLE u(a, b); CREATE INDEX u_a ON u(a); INSERT INTO u VALUES(1, 1), (2, 2), (3, 3)") == 0, "u");
		long before = lastEvent();
		plan(app, "SELECT * FROM u WHERE a = ?", "SEARCH u USING INDEX u_a (a=?)");
		plan(app, "-- why\nUPDATE u SET b = 0 WHERE b = ?; DELETE FROM u", "SCAN u");
		plan(app, "INSERT INTO u VALUES(4, 4)");
		check(lastEvent() == before, "explaining made events");
		check(!holds(app, "1 = 2"), "a condition that does not hold");
		check(holds(app, "changes() = 3"), "changes() is still that of the app's INSERT");
		check(holds(app, "(SELECT count(*) = 3 AND sum(b) = 6 FROM u)"), "nothing was run");
		check(lastEvent() > before, "the app's own statements still make events");

		String[] r = tree(app, "SELECT * FROM u, u AS v ORDER BY u.b", 65536);
		check(r.length == 2 + 3 * 3 && r[3].equals("0") && r[4].equals("SCAN u") && r[7].equals("SCAN v"), "three steps: " + String.join(", ", r));
		r = tree(app, "SELECT * FROM u", 5);
		check(r[0] == null && r[1] != null && r.length == 5 && r[4].equals("SCAN u"), "a plan without its tree");
		r = tree(app, "SELECT nope FROM u", 65536);
		check(r.length == 2, "no plan of what does not compile");
		r = tree(app, "PRAGMA table_info(u)", 65536);
		check(r.length == 2 && r[1] == null, "no plan of a PRAGMA");

		check(Helper.exec(app, "BEGIN EXCLUSIVE; CREATE TEMP TABLE own(x); CREATE TABLE fresh(y)") == 0, "begin");
		plan(app, "SELECT * FROM own WHERE x IN (SELECT y FROM fresh)", "SCAN own");
		check(Helper.autocommit(app) == 0, "the transaction is still open");
		check(Helper.exec(app, "ROLLBACK; DROP TABLE u") == 0, "the end");
	}

	/** On the app's own connection, as it is while a statement waits. */
	static void statementTrees(long app, long srv) throws DebugEngineException {
		String[] r = tree(app, "SELECT s FROM t WHERE s = 'h\u00e9llo \ud83d\ude00' AND id = ?", 65536);
		check(r[0].contains("VARIABLE(?,1)") && r[0].contains("h\u00e9llo \ud83d\ude00") && r[1] == null, "a tree: " + r[0] + r[1]);
		// what a connection of the debugger's own cannot do: a locked database, and a temporary table
		check(Helper.exec(app, "BEGIN EXCLUSIVE; CREATE TEMP TABLE mine(x); INSERT INTO t VALUES(2, 'two')") == 0, "begin");
		String e = error(srv, "SELECT x FROM mine", 65536);
		check(!e.equals("none"), "the debugger's connection sees the temporary table");
		r = tree(app, "INSERT INTO t SELECT x, 'n' FROM mine", 65536);
		check(r[0].contains("INSERT") && r[1] == null, "a tree in a transaction: " + r[0] + r[1]);
		check(Helper.autocommit(app) == 0, "the transaction is still open");
		// neither compiled nor run: this one would work as it is compiled
		check(Helper.exec(app, "ROLLBACK; PRAGMA foreign_keys = 0; CREATE TABLE p(id PRIMARY KEY); CREATE TABLE c(p REFERENCES p)") == 0, "tables");
		r = tree(app, "PRAGMA foreign_keys = 1", 65536);
		check(r[0] == null && r[1] == null, "a PRAGMA: " + r[0] + r[1]);
		check(Helper.exec(app, "INSERT INTO c VALUES(1)") == 0, "the PRAGMA was carried out");
		r = tree(app, "BEGIN EXCLUSIVE;", 65536);
		check(r[0] == null && r[1] == null && Helper.autocommit(app) == 1, "BEGIN: " + r[0] + r[1]);
		r = tree(app, "DELETE FROM c", 65536);
		check(r[0].contains("DELETE") && r[1] == null, "a DELETE: " + r[0] + r[1]);
		check(holds(app, "(SELECT count(*) FROM c) = 1"), "the DELETE compiles only");
		r = tree(app, "SELECT nope FROM t", 65536);
		check(r[0] != null && r[0].contains("nope") && "no such column: nope".equals(r[1]), "a tree with an error: " + r[0] + r[1]);
		r = tree(app, "SELECT FROM", 65536);
		check(r[0] == null && r[1].contains("syntax error"), "a syntax error: " + r[0] + r[1]);
		r = tree(app, "SELECT s, id FROM t", 50);
		check(r[0] == null && r[1].equals("the parse tree is too long or too deep to print"), "over the limit: " + r[0] + r[1]);
		check(Helper.exec(app, "DROP TABLE c; DROP TABLE p") == 0, "drop");
	}

	static String[] tree(long app, String sql, int max) throws DebugEngineException {
		return NativeBridge.explainStatement(app, sql.getBytes(StandardCharsets.UTF_8), max);
	}
}
