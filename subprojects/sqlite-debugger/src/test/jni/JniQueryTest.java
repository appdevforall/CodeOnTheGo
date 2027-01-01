import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.appdevforall.sqlitedebugger.engine.DebugEngineException;
import org.appdevforall.sqlitedebugger.engine.NativeBridge;

/**
 * The real JNI query path (sqlitedbg_jni.c over sqlitedbg.c) on a host JVM, against a SQLite built like requery's. test.sh builds libsqlite3x.so, libsqlitedbg.so (no SQLITE_CORE) and libhosthelper.so and runs this with them. It calls NativeBridge directly; the Kotlin above it is covered by the JVM unit tests with a fake engine.
 */
public class JniQueryTest {
	static int failures, checks;

	static final long FAR = Long.MAX_VALUE / 2;

	static final int MAX = 1 << 30;

	static final String COMMITTED = "7 out of memory while reading the rows the statement returned; the write was committed, so do "
			+ "not repeat it";

	/** Reads t four times over: far longer than the cap, and it holds the lock from its first step. */
	static final String LONG_READ = "SELECT count(*) FROM t a, t b, t c, t d WHERE a.id + b.id + c.id + d.id < 0";

	public static void main(String[] a) throws Exception {
		System.loadLibrary("sqlite3x");
		System.loadLibrary("sqlitedbg");
		System.loadLibrary("hosthelper");

		try {
			NativeBridge.openServer("/nonexistent/x.db".getBytes(StandardCharsets.UTF_8), false);
			check(false, "open before install");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 21, "SQLITE_MISUSE before any app connection");
		}
		eq(NativeBridge.install(), 0, "install");
		eq(NativeBridge.install(), 0, "install twice");

		Path dir = Files.createTempDirectory("jniquery");
		String path = dir.resolve("app.db").toString();
		long app = Helper.open(path);
		eq(Helper.exec(app, "CREATE TABLE t(id INTEGER, r REAL, s TEXT, b BLOB)"), 0, "create");
		eq(Helper.exec(app, "INSERT INTO t VALUES(1, 1.5, 'one', x'0102'),(2, NULL, 'héllo €', x''),(3, 3e999, NULL, NULL)"), 0,
				"insert");
		eq(Helper.exec(app, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<300) INSERT INTO t(id) SELECT x+10 FROM c"),
				0, "insert 300");

		Object[] conns = NativeBridge.connections();
		eq(((String[]) conns[1]).length, 1, "one app connection");
		eq(((String[]) conns[1])[0], path, "its path");

		// setRowCapture reaches the extension: rows are recorded only while it is on (and a client is connected)
		NativeBridge.setClientConnected(true);
		long rowsBefore = rowEvents();
		eq(Helper.exec(app, "SELECT id FROM t WHERE id < 3"), 0, "read with row recording off");
		eq(rowEvents(), rowsBefore, "no row events while row recording is off");
		NativeBridge.setRowCapture(1, 0, 0);
		eq(Helper.exec(app, "SELECT id FROM t WHERE id < 3"), 0, "read with row recording on");
		eq(rowEvents(), rowsBefore + 1, "one row event: one row per statement");
		eq(newestRowStatementSql(), "SELECT id FROM t WHERE id < 3", "the row event names its own statement event (ADFA-7379)");
		NativeBridge.setRowCapture(0, 0, 0);
		eq(Helper.exec(app, "SELECT id FROM t WHERE id < 3"), 0, "read with row recording off again");
		eq(rowEvents(), rowsBefore + 1, "off again");
		NativeBridge.setClientConnected(false);

		byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
		long srv = NativeBridge.openServer(bytes, false);
		check(srv != 0, "server handle");

		// the statements query's description names for a slow or damaged database (ADFA-7867)
		check(q(srv, "EXPLAIN QUERY PLAN SELECT s FROM t WHERE id = 2").rows.get(0)[3].toString().startsWith("SCAN t"), "a full scan in the plan");
		eq(q(srv, "PRAGMA integrity_check").rows.get(0)[0], "ok", "integrity_check");
		eq(q(srv, "PRAGMA foreign_key_check").rows.size(), 0, "no foreign key broken yet");
		// created after srv read the schema: these PRAGMAs do not notice that themselves
		eq(Helper.exec(app, "CREATE TABLE orphan(id INTEGER PRIMARY KEY, t_id INTEGER REFERENCES orphan(id))"), 0, "create orphan");
		eq(Helper.exec(app, "INSERT INTO orphan VALUES(4, 4), (5, 99)"), 0, "the app does not enforce foreign keys");
		List<Object[]> broken = q(srv, "PRAGMA foreign_key_check").rows;
		eq(broken.size(), 1, "one broken row");
		eq(Arrays.asList(broken.get(0)), Arrays.<Object> asList("orphan", 5L, "orphan", 0L), "its table, rowid, parent and key");
		eq(Helper.exec(app, "CREATE TABLE late(a UNIQUE REFERENCES orphan(id))"), 0, "create late");
		eq(q(srv, "/* c */ pragma index_list(late)").rows.size(), 1, "index_list of a new table");
		check(q(srv, "Explain Query Plan SELECT id FROM orphan WHERE t_id = 4").rows.get(0)[3].toString().startsWith("SCAN"), "no index yet");
		eq(Helper.exec(app, "CREATE INDEX orphan_t ON orphan(t_id)"), 0, "the app adds the index");
		check(q(srv, "Explain Query Plan SELECT id FROM orphan WHERE t_id = 4").rows.get(0)[3].toString().contains("orphan_t"),
				"the plan uses the new index");
		eq(Helper.exec(app, "DROP TABLE late"), 0, "drop late");
		eq(Helper.exec(app, "DROP TABLE orphan"), 0, "drop orphan");

		// value types
		Result r = q(srv, "SELECT id, r, s, b FROM t WHERE id < 10 ORDER BY id");
		eq(Arrays.asList(r.columns), Arrays.asList("id", "r", "s", "b"), "columns");
		eq(r.rows.size(), 3, "rows");
		eq(r.rows.get(0)[0], 1L, "long");
		eq(r.rows.get(0)[1], 1.5, "double");
		eq(r.rows.get(0)[2], "one", "text");
		check(Arrays.equals((byte[]) r.rows.get(0)[3], new byte[]{1, 2}), "blob");
		eq(r.rows.get(1)[1], null, "null");
		eq(r.rows.get(1)[2], "héllo €", "utf8 text");
		eq(((byte[]) r.rows.get(1)[3]).length, 0, "empty blob");
		eq(r.rows.get(2)[1], Double.POSITIVE_INFINITY, "infinity");
		eq(r.hasMore, false, "no more");
		eq(r.truncated, 0L, "nothing cut");

		// paging: 300 rows with id >= 10
		String all = "SELECT id FROM t WHERE id >= 10 ORDER BY id";
		r = query(srv, all, new Object[0], 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 100, "page 1");
		eq(r.hasMore, true, "has more after a full page");
		r = query(srv, all, new Object[0], 100, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], 111L, "page 2 starts after the offset");
		r = query(srv, all, new Object[0], 200, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 100, "page 3");
		eq(r.hasMore, false, "exactly the last row of the last page: no more");
		r = query(srv, all, new Object[0], 299, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 1, "last page");
		eq(r.rows.get(0)[0], 310L, "last id");
		r = query(srv, all, new Object[0], 5000, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 0, "past the end");
		eq(r.hasMore, false, "past the end has no more");

		// M4: the total-bytes budget. 8 bytes per number: 3 numbers = 24 a row, 4 rows fit in 100.
		String nums = "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<50) SELECT x, x, x FROM c";
		r = query(srv, nums, new Object[0], 0, 1000, 4096, 1024, 100, FAR);
		eq(r.rows.size(), 4, "budget 100 holds 4 rows of 24");
		eq(r.hasMore, true, "budget reached: has more");
		r = query(srv, nums, new Object[0], 4, 1000, 4096, 1024, 100, FAR);
		eq(r.rows.get(0)[0], 5L, "the next page starts where the budget stopped");
		r = query(srv, nums, new Object[0], 0, 1000, 4096, 1024, 24 * 50, FAR);
		eq(r.rows.size(), 50, "a budget of exactly the whole result holds it");
		eq(r.hasMore, false, "and has no more");
		// text and blob count the bytes kept, not the bytes stored
		String fat = "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<5) "
				+ "SELECT substr(hex(zeroblob(1000)), 1, 1000), zeroblob(500) FROM c";
		r = query(srv, fat, new Object[0], 0, 1000, 4096, 1024, 3200, FAR);
		eq(r.rows.size(), 2, "1500 bytes a row: 2 rows in 3200");
		eq(r.hasMore, true, "fat rows: has more");
		r = query(srv, fat, new Object[0], 0, 1000, 100, 100, 3200, FAR);
		eq(r.rows.size(), 5, "cells cut to 100 bytes cost 200 a row: all 5 fit");
		// the first row always goes in, so a page makes progress
		r = query(srv, fat, new Object[0], 0, 1000, 4096, 1024, 10, FAR);
		eq(r.rows.size(), 1, "one row over the budget is still returned");
		eq(r.hasMore, true, "and more follows");

		// L11: per-cell truncation, exactly at the limit is whole
		r = query(srv, "SELECT x'01020304', x'0102030405', 'abcd', 'abcde'", new Object[0], 0, 10, 4, 4, MAX, FAR);
		eq(((byte[]) r.rows.get(0)[0]).length, 4, "blob at the limit");
		eq(((byte[]) r.rows.get(0)[1]).length, 4, "blob over the limit is cut");
		eq(r.rows.get(0)[2], "abcd", "text at the limit");
		eq(r.rows.get(0)[3], "abcd", "text over the limit is cut");
		eq(r.truncated, 2L, "two cells cut");
		eq(r.cut, set(1L, 3L), "cut cells are the over-limit blob and text, not the ones at the limit");
		r = query(srv, "SELECT x'01020304', x'0102030405', 'abcd', 'abcde' UNION ALL SELECT x'0102030405', x'01', 'abcde', 'a'",
				new Object[0], 0, 10, 4, 4, MAX, FAR);
		eq(r.cut, set(1L, 3L, 4L, 6L), "indexes are row * columns + column");
		eq(r.truncated, 4L, "four cells cut");
		// a character is never split: 'a' + 3 emoji of 4 bytes, 6 bytes allowed
		r = query(srv, "SELECT 'a' || '😀😀😀', x'0102030405'", new Object[0], 0, 10, 6, 3, MAX, FAR);
		eq(r.rows.get(0)[0], "a😀", "text cut at a character boundary");
		eq(((byte[]) r.rows.get(0)[1]).length, 3, "blob cut");
		eq(r.cut, set(0L, 1L), "both cut");
		// a row left out by the budget takes its cut cells with it
		r = query(srv, "SELECT 'abcde' UNION ALL SELECT 'abcde'", new Object[0], 0, 10, 4, 4, 6, FAR);
		eq(r.rows.size(), 1, "the second row would pass the budget");
		eq(r.cut, set(0L), "only the kept row's cut cell is reported");
		eq(r.truncated, 1L, "and counted");

		// bound values of every type
		r = query(srv, "SELECT ?, ?, ?, ?, ?", new Object[]{7L, 2.25, "a😀b", new byte[]{9, 8, 7}, null}, 0, 10, 4096, 1024,
				MAX, FAR);
		Object[] row = r.rows.get(0);
		eq(row[0], 7L, "arg long");
		eq(row[1], 2.25, "arg double");
		eq(row[2], "a😀b", "arg text");
		check(Arrays.equals((byte[]) row[3], new byte[]{9, 8, 7}), "arg blob");
		eq(row[4], null, "arg null");
		eq(codeOf(srv, "SELECT ?", new Object[0], FAR), 25, "too few args: SQLITE_RANGE, not a NULL parameter");
		eq(codeOf(srv, "SELECT ?, ?", new Object[]{1L}, FAR), 25, "one arg of two: SQLITE_RANGE");
		eq(codeOf(srv, "SELECT 1", new Object[]{1L}, FAR), 25, "an arg for no parameter: SQLITE_RANGE");
		try {
			query(srv, "SELECT ?, ?", new Object[]{1L}, 0, 100, 4096, 1024, MAX, FAR);
			check(false, "a statement with two parameters and one argument ran");
		} catch (DebugEngineException e) {
			check(e.getMessage().contains("2 parameter") && e.getMessage().contains("1 argument"), "the message names both counts: " + e.getMessage());
		}
		eq(codeOf(srv, "SELECT ?", new Object[]{1L, 2L}, FAR), 25, "too many args: SQLITE_RANGE");
		eq(codeOf(srv, "SELECT ?", new Object[]{new Object()}, FAR), 21, "unsupported arg type: SQLITE_MISUSE");
		r = query(srv, "SELECT ?2, ?1", new Object[]{"one", "two"}, 0, 10, 4096, 1024, MAX, FAR);
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList("two", "one"), "?NNN in an array binds by number");

		// by name: each prefix, written with it or bare
		r = named(srv, "SELECT :a, @b, $c, :a", new Object[]{1L, "x", null}, new String[]{":a", "b", "$c"}, 0, 10, 4096, 1024, MAX,
				FAR);
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList(1L, "x", null, 1L), "named: :a, @b, $c, and :a again");
		r = named(srv, "SELECT ?2, ?1", new Object[]{"one", "two"}, new String[]{"?1", "?2"}, 0, 10, 4096, 1024, MAX, FAR);
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList("two", "one"), "named: ?NNN by its own name");
		r = named(srv, "SELECT :€", new Object[]{9L}, new String[]{"€"}, 0, 10, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], 9L, "named: a non-ASCII name");
		r = named(srv, "SELECT 1", new Object[0], new String[0], 0, 10, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], 1L, "named: no parameters, no names");
		eq(namedRefusal(srv, "SELECT :a, :b", new Object[]{1L}, new String[]{"a"}), "25 no value was given for parameter :b",
				"named: a parameter left out");
		eq(namedRefusal(srv, "SELECT :a", new Object[]{1L, 2L}, new String[]{"a", "zz"}),
				"25 the statement has no parameter named zz", "named: a misspelt name");
		eq(namedRefusal(srv, "SELECT :a", new Object[]{1L, 2L}, new String[]{"a", ":a"}), "25 parameter :a is given more than once",
				"named: bare and prefixed");
		eq(namedRefusal(srv, "SELECT :a, ?", new Object[]{1L}, new String[]{"a"}),
				"25 parameter 2 has no name (a ? or a gap in the ?NNN numbers): pass args as an array instead", "named: an anonymous ?");
		eq(namedRefusal(srv, "SELECT ?2", new Object[]{1L}, new String[]{"?2"}),
				"25 parameter 1 has no name (a ? or a gap in the ?NNN numbers): pass args as an array instead", "named: a gap in ?NNN");
		eq(namedRefusal(srv, "SELECT ?1, ?3", new Object[]{1L, 3L}, new String[]{"?1", "?3"}),
				"25 parameter 2 has no name (a ? or a gap in the ?NNN numbers): pass args as an array instead",
				"named: a gap in the middle of ?NNN");
		// one bare key binds every prefix of that name
		r = named(srv, "SELECT :id, @id", new Object[]{7L}, new String[]{"id"}, 0, 10, 4096, 1024, MAX, FAR);
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList(7L, 7L), "named: a bare key binds :id and @id");
		// an unknown key over 100 bytes is shown cut on a whole character, never mid-character
		for (String unit : new String[]{"\u65e5", "x\u00e9"}) {
			String key = unit.repeat(80);
			String got = namedRefusal(srv, "SELECT :a", new Object[]{1L, 2L}, new String[]{"a", key});
			String head = "25 the statement has no parameter named ";
			check(got != null && got.startsWith(head), "named: long key refused: " + got);
			String shown = got.substring(head.length());
			check(shown.indexOf('\uFFFD') < 0, "named: long key shown without U+FFFD: " + shown);
			check(key.startsWith(shown) && shown.length() > 0 && shown.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 100,
					"named: long key shown as a whole-character prefix of at most 100 bytes: " + shown);
		}
		eq(namedRefusal(srv, "SELECT :a", new Object[]{1L}, new String[]{":b"}),
				"25 the statement has no parameter named :b, and no value was given for parameter :a",
				"named: a prefixed key matches only that prefix");
		eq(namedRefusal(srv, "SELECT id FROM t WHERE id = :id", new Object[]{1L}, new String[]{"idx"}),
				"25 the statement has no parameter named idx, and no value was given for parameter :id",
				"named: a misspelt key is named although a parameter also has no value");

		// declared types: the column's, or null for an expression
		r = q(srv, "SELECT id, r, s, b, id + 1, NULL FROM t LIMIT 1");
		eq(Arrays.asList(r.declaredTypes), Arrays.asList("INTEGER", "REAL", "TEXT", "BLOB", null, null), "declared types");
		// a declared type is cut to 256 bytes on a character boundary: SQLite keeps any run of identifiers as the
		// type, and the types are outside maxTotal, so 50 copies of a 10 KB type must not all be copied whole
		String longType = "T" + "y".repeat(10 * 1024);
		eq(Helper.exec(app, "CREATE TABLE longtype(x " + longType + ")"), 0, "a column with a 10 KB declared type");
		r = q(srv, "SELECT " + String.join(", ", java.util.Collections.nCopies(50, "x")) + " FROM longtype");
		eq(r.declaredTypes.length, 50, "50 declared types");
		int wrong = 0;
		for (String d : r.declaredTypes) {
			if (!longType.substring(0, 256).equals(d))
				wrong++;
		}
		eq(wrong, 0, "declared types other than the type's first 256 bytes (the first is "
				+ (r.declaredTypes[0] == null ? "null" : r.declaredTypes[0].length() + " chars") + ")");
		// a three-byte character at bytes 255..257 is left out whole, not cut to an invalid prefix
		String straddle = "T" + "a".repeat(254) + "\u65e5".repeat(10);
		eq(Helper.exec(app, "CREATE TABLE straddle(x " + straddle + ")"), 0, "a column with a character across byte 256");
		r = q(srv, "SELECT x FROM straddle");
		eq(r.declaredTypes[0], straddle.substring(0, 255), "a declared type cut before the character across byte 256");
		check(r.declaredTypes[0].indexOf('\uFFFD') < 0, "the cut declared type has no U+FFFD");
		String exact = "T" + "z".repeat(255);
		eq(Helper.exec(app, "CREATE TABLE exacttype(x " + exact + ")"), 0, "a column with a declared type of exactly 256 bytes");
		eq(q(srv, "SELECT x FROM exacttype").declaredTypes[0], exact, "a declared type of exactly 256 bytes comes back whole");
		// a column name is cut the same way: a quoted name can be any length, and SELECT * names it per column
		String longName = "\u65e5".repeat(3500); // 10500 bytes; 256 bytes would end inside the 86th character
		eq(Helper.exec(app, "CREATE TABLE longname(\"" + longName + "\")"), 0, "a column with a 10 KB name");
		r = q(srv, "SELECT " + String.join(", ", java.util.Collections.nCopies(50, "*")) + " FROM longname");
		eq(r.columns.length, 50, "50 columns");
		wrong = 0;
		for (String c : r.columns) {
			if (!longName.substring(0, 85).equals(c))
				wrong++;
		}
		eq(wrong, 0, "column names other than the name's first 85 characters (255 bytes; the first is "
				+ (r.columns[0] == null ? "null" : r.columns[0].length() + " chars") + ")");
		eq(codeOf(srv, "SELEKT 1", new Object[0], FAR), 1, "syntax error: SQLITE_ERROR");

		// one statement per call: SQLite compiles only the first, so a second is refused, not dropped
		String more = "1 the SQL holds more than one statement; run one statement per call";
		eq(refusal(srv, "SELECT 1; SELECT 2"), more, "two statements");
		eq(refusal(srv, "SELECT 1;\n-- why\nSELECT id FROM t"), more, "a statement after a comment");
		eq(refusal(srv, "SELECT 1; DELETE FROM t"), more, "a write the authorizer refuses at prepare time is a second statement, not SQLITE_AUTH");
		eq(refusal(srv, "SELECT 1; nonsense"), more, "a second statement that fails to prepare");
		eq(refusal(srv, "EXPLAIN QUERY PLAN SELECT id FROM t; SELECT 2"), more, "what explain_query_plan sends for two statements");
		eq(refusal(srv, "-- only a comment"), "1 the SQL holds no statement, only whitespace or comments", "no statement");
		eq(refusal(srv, " ;\n"), "1 the SQL holds no statement, only whitespace or comments", "only a semicolon");
		eq(refusal(srv, "SELECT 1\0; DELETE FROM t"), "1 the SQL holds a NUL character, and SQLite reads no further than it", "a NUL");
		for (String sql : new String[]{"SELECT 41 + 1;", "SELECT 41 + 1 ;  \n\t", "SELECT 41 + 1; -- done", "SELECT 41 + 1 /* c */;;",
				"SELECT 41 + 1; /* open", "-- why\n;SELECT 41 + 1"}) {
			eq(refusal(srv, sql), null, "accepted: " + sql);
			eq(q(srv, sql).rows.get(0)[0], 42L, "and run: " + sql);
		}
		eq(q(srv, "SELECT count(*) FROM t WHERE id = 1").rows.get(0)[0], 1L, "nothing deleted");

		// a refused write is SQLITE_AUTH, and the data is untouched
		eq(codeOf(srv, "INSERT INTO t(id) VALUES(5)", new Object[0], FAR), 23, "write refused: SQLITE_AUTH");
		eq(codeOf(srv, "DELETE FROM t", new Object[0], FAR), 23, "delete refused: SQLITE_AUTH");
		eq(q(srv, "SELECT count(*) FROM t WHERE id = 5").rows.get(0)[0], 0L, "nothing written");

		// H3: a transaction cannot be opened, so the app is never locked out
		for (String sql : new String[]{"BEGIN", "BEGIN IMMEDIATE", "SAVEPOINT s", "PRAGMA locking_mode=EXCLUSIVE", "PRAGMA busy_timeout=60000"}) {
			eq(codeOf(srv, sql, new Object[0], FAR), 23, sql + " refused: SQLITE_AUTH");
			q(srv, "SELECT count(*) FROM t");
			eq(Helper.exec(app, "INSERT INTO t(id) VALUES(4242)"), 0, "the app can write after " + sql);
			Helper.exec(app, "DELETE FROM t WHERE id = 4242");
		}

		// the deadline stops a statement that never ends, and the connection stays usable
		long t0 = System.currentTimeMillis();
		eq(codeOf(srv, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c) SELECT count(*) FROM c", new Object[0], t0 + 300), 9,
				"deadline: SQLITE_INTERRUPT");
		long took = System.currentTimeMillis() - t0;
		check(took >= 250 && took < 3000, "the deadline stopped it in " + took + " ms");
		eq(codeOf(srv, "SELECT 1", new Object[0], t0 - 1), 9, "a deadline already past: SQLITE_INTERRUPT");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "usable after the deadline");
		eq(Helper.exec(app, "INSERT INTO t(id) VALUES(4243)"), 0, "the app can write after an interrupted query");
		Helper.exec(app, "DELETE FROM t WHERE id = 4243");

		// the server connection is not listed
		eq(((String[]) NativeBridge.connections()[1]).length, 1, "server not listed");
		// The SQL the sqlite3 shell tools send (DatabaseTools, ADFA-7301), on this read-only server connection
		eq(Helper.exec(app, "CREATE TABLE parent(id INTEGER PRIMARY KEY, code TEXT UNIQUE)"), 0, "fk parent");
		eq(Helper.exec(app, "CREATE TABLE lines(id INTEGER PRIMARY KEY, pid INTEGER REFERENCES parent, x REAL)"), 0, "fk child");
		eq(Helper.exec(app, "CREATE TABLE notes(id INTEGER PRIMARY KEY, pcode TEXT REFERENCES parent(code))"), 0, "fk child 2");
		eq(Helper.exec(app, "CREATE INDEX notes_pcode ON notes(pcode)"), 0, "fk index");
		eq(Helper.exec(app, "CREATE TABLE g(a INTEGER, b AS (a + 1), c TEXT) "), 0, "generated column");
		eq(Helper.exec(app, "CREATE TABLE w(k TEXT PRIMARY KEY, v) WITHOUT ROWID"), 0, "without rowid");
		eq(Helper.exec(app, "INSERT INTO lines VALUES(1, NULL, 0.1),(2, NULL, 1e300)"), 0, "fk rows");
		r = q(srv, "SELECT s.name, f.id, f.\"table\", f.\"from\", f.\"to\" FROM sqlite_master AS s, "
				+ "pragma_foreign_key_list(s.name) AS f WHERE s.type = 'table' ORDER BY s.name, f.id, f.seq");
		eq(r.rows.size(), 2, "lint: both foreign keys listed");
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList("lines", 0L, "parent", "pid", null), "lint: a key naming no parent column");
		eq(Arrays.asList(r.rows.get(1)), Arrays.asList("notes", 0L, "parent", "pcode", "code"), "lint: a key naming one");
		r = query(srv, "SELECT name FROM pragma_table_info(?) WHERE pk > 0 ORDER BY pk", new Object[]{"parent"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], "id", "lint: the parent's primary key");
		r = query(srv, "EXPLAIN QUERY PLAN SELECT 1 FROM \"lines\" WHERE \"lines\".\"pid\"=?", new Object[]{null}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[3], "SCAN lines", "lint: an uncovered key scans the child");
		r = query(srv, "EXPLAIN QUERY PLAN SELECT 1 FROM \"notes\" WHERE \"notes\".\"pcode\"=?", new Object[]{null}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[3], "SEARCH notes USING COVERING INDEX notes_pcode (pcode=?)", "lint: a covered key, as the shell's glob expects");
		r = query(srv, "SELECT name, hidden FROM pragma_table_xinfo(?)", new Object[]{"g"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(1)[1], 2L, "dump: a virtual generated column is hidden 2");
		// get_template_variables (ADFA-7302): its SQL, as DatabaseTools.TemplateReader sends it, through the authorizer, on a
		// schema with a view, a trigger and FTS5 tables (one whose module name is quoted, as SQLite allows)
		eq(Helper.exec(app, "CREATE VIEW lines_v AS SELECT id FROM lines"), 0, "a view");
		eq(Helper.exec(app, "CREATE TRIGGER lines_ai AFTER INSERT ON lines BEGIN SELECT 1; END"), 0, "a trigger");
		eq(Helper.exec(app, "CREATE VIRTUAL TABLE docs USING fts5(body)"), 0, "fts5 table");
		eq(Helper.exec(app, "CREATE VIRTUAL TABLE dq USING \"fts5\"(body)"), 0, "fts5 table with a quoted module name");
		eq(Helper.exec(app, "CREATE TABLE docs_extra(a)"), 0, "a plain table that starts with the virtual table's name");
		r = q(srv, "SELECT name, type, wr FROM pragma_table_list WHERE schema = 'main' AND type <> 'view' ORDER BY name");
		List<Object> listed = new ArrayList<>();
		for (Object[] tl : r.rows)
			listed.add(tl[0] + ":" + tl[1] + ":" + tl[2]);
		check(listed.contains("w:table:1") && listed.contains("parent:table:0"), "template: table list with WITHOUT ROWID " + listed);
		r = q(srv, "SELECT t.name, c.name, c.type, c.\"notnull\", c.dflt_value, c.pk, c.hidden FROM pragma_table_list AS t, "
				+ "pragma_table_xinfo(t.name, t.schema) AS c WHERE t.schema = 'main' AND t.type <> 'view' ORDER BY t.name, c.cid");
		boolean sawGenerated = false;
		for (Object[] col : r.rows)
			sawGenerated |= "g".equals(col[0]) && "b".equals(col[1]) && Long.valueOf(2).equals(col[6]);
		check(sawGenerated, "template: columns, a generated one hidden 2");
		r = q(srv, "SELECT t.name, il.name, il.\"unique\", il.origin, il.partial, ii.name FROM pragma_table_list AS t, "
				+ "pragma_index_list(t.name, t.schema) AS il, pragma_index_xinfo(il.name, t.schema) AS ii "
				+ "WHERE t.schema = 'main' AND t.type IN ('table', 'shadow') AND ii.key = 1 ORDER BY t.name, il.name, ii.seqno");
		List<Object> indexed = new ArrayList<>();
		for (Object[] ix : r.rows)
			indexed.add(ix[0] + "." + ix[1] + "." + ix[3] + "." + ix[5]);
		check(indexed.contains("notes.notes_pcode.c.pcode") && indexed.contains("parent.sqlite_autoindex_parent_1.u.code"),
				"template: index columns " + indexed);
		check(indexed.contains("docs_idx.sqlite_autoindex_docs_idx_1.pk.segid"), "template: a shadow table's index " + indexed);
		r = q(srv, "SELECT t.name, f.id, f.\"table\", f.\"from\", f.\"to\", f.on_update, f.on_delete FROM pragma_table_list AS t, "
				+ "pragma_foreign_key_list(t.name, t.schema) AS f WHERE t.schema = 'main' AND t.type = 'table' "
				+ "ORDER BY t.name, f.id, f.seq");
		eq(r.rows.size(), 2, "template: foreign keys");
		eq(r.rows.get(0)[6], "NO ACTION", "template: on_delete");
		for (String pragma : new String[]{"user_version", "journal_mode", "page_size", "page_count"}) {
			check(q(srv, "PRAGMA " + pragma).rows.size() == 1, "template: PRAGMA " + pragma + " reads");
		}
		r = q(srv, "SELECT type, name, tbl_name, CASE WHEN type = 'table' THEN sql END FROM sqlite_master "
				+ "WHERE type IN ('view', 'trigger') OR (type = 'table' AND sql LIKE 'CREATE VIRTUAL TABLE%') ORDER BY type, name");
		List<Object> objects = new ArrayList<>();
		for (Object[] o : r.rows)
			objects.add(Arrays.asList(o));
		eq(objects, Arrays.asList(
				Arrays.asList("table", "docs", "docs", "CREATE VIRTUAL TABLE docs USING fts5(body)"),
				Arrays.asList("table", "dq", "dq", "CREATE VIRTUAL TABLE dq USING \"fts5\"(body)"),
				Arrays.asList("trigger", "lines_ai", "lines", null),
				Arrays.asList("view", "lines_v", "lines_v", null)), "template: views, triggers and virtual tables, as written");
		// dump of a virtual table: its shadow tables are found by name and type 'shadow', and the server's authorizer allows it
		r = query(srv, "SELECT name FROM pragma_table_list WHERE schema = 'main' AND type = 'shadow' "
				+ "AND substr(name, 1, length(?) + 1) = ? || '_' ORDER BY name", new Object[]{"docs", "docs"}, 0, 100, 4096, 1024, MAX, FAR);
		List<Object> shadowNames = new ArrayList<>();
		for (Object[] shadow : r.rows)
			shadowNames.add(shadow[0]);
		eq(shadowNames, Arrays.asList("docs_config", "docs_content", "docs_data", "docs_docsize", "docs_idx"),
				"dump: the shadow tables of a virtual table, and not docs_extra");
		eq(Helper.exec(app, "DROP TABLE docs"), 0, "drop the fts5 table");
		eq(Helper.exec(app, "DROP TABLE docs_extra"), 0, "drop the plain table");
		eq(Helper.exec(app, "DROP TABLE dq"), 0, "drop the quoted fts5 table");
		eq(Helper.exec(app, "DROP TRIGGER lines_ai"), 0, "drop the trigger");
		eq(Helper.exec(app, "DROP VIEW lines_v"), 0, "drop the view");
		// export asks for the column count with a LIMIT 0 wrapper: SQLite must stop before stepping the inner query, so
		// an endless one (here a recursive CTE with no end) returns at once, with its columns and no rows
		long probeStart = System.currentTimeMillis();
		r = query(srv, "SELECT * FROM (\nWITH RECURSIVE c(x, y) AS (SELECT 1, 2 UNION ALL SELECT x + 1, y FROM c) SELECT x, y FROM c\n) LIMIT 0",
				new Object[0], 0, 1, 4096, 1024, MAX, System.currentTimeMillis() + 3000);
		eq(r.columns.length, 2, "export: the wrapper reports the column count");
		eq(r.rows.size(), 0, "export: and runs no row");
		check(System.currentTimeMillis() - probeStart < 2000, "export: the wrapper did not step the inner query");
		r = query(srv, "SELECT wr FROM pragma_table_list WHERE schema = 'main' AND name = ?", new Object[]{"w"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], 1L, "dump: pragma_table_list knows WITHOUT ROWID");
		// dump pages a WITHOUT ROWID table by its primary key, with the key's collations; the COLLATE goes on the
		// parameters, as on the columns it keeps SQLite from searching the index
		eq(Helper.exec(app, "CREATE TABLE wk(a TEXT, b INTEGER, c, PRIMARY KEY(a COLLATE NOCASE, b)) WITHOUT ROWID"), 0, "composite key");
		eq(Helper.exec(app, "INSERT INTO wk VALUES('a', 1, 0), ('B', 1, 0), ('b', 2, 0), ('C', 0, 0)"), 0, "composite key rows");
		r = query(srv, "SELECT x.name, x.coll FROM pragma_index_list(?) AS l, pragma_index_xinfo(l.name) AS x "
				+ "WHERE l.origin = 'pk' AND x.key ORDER BY x.seqno", new Object[]{"wk"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 2, "dump: the primary key's columns");
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList("a", "NOCASE"), "dump: the first, with its collation");
		eq(Arrays.asList(r.rows.get(1)), Arrays.asList("b", "BINARY"), "dump: the second");
		String wkPage = "SELECT \"a\", \"b\" FROM \"wk\" WHERE (\"a\", \"b\") > (? COLLATE \"NOCASE\", ? COLLATE \"BINARY\") "
				+ "ORDER BY \"a\" COLLATE \"NOCASE\", \"b\" COLLATE \"BINARY\"";
		r = query(srv, "EXPLAIN QUERY PLAN " + wkPage, new Object[]{"b", 1L}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[3], "SEARCH wk USING PRIMARY KEY ((a,b)>(?,?))", "dump: a page seeks in the primary key");
		r = query(srv, wkPage, new Object[]{"b", 1L}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 2, "dump: the rows after ('b', 1) without case");
		eq(Arrays.asList(r.rows.get(0)), Arrays.asList("b", 2L), "dump: ('b', 2), equal in a but after in b");
		eq(Arrays.asList(r.rows.get(1)), Arrays.asList("C", 0L), "dump: then 'C', after 'b' without case");
		eq(Helper.exec(app, "DROP TABLE wk"), 0, "drop the composite key table");
		// a TEXT key is carried as its bytes: read back as a String, invalid UTF-8 became U+FFFD, and the next page started
		// after other bytes. Paging one row at a time as dump does, every row comes once; the String round trip skipped
		// 'é' and '中' after X'80', and repeated X'FF' for ever (the same cursor each page).
		eq(Helper.exec(app, "CREATE TABLE kt(k TEXT PRIMARY KEY) WITHOUT ROWID"), 0, "a TEXT key");
		eq(Helper.exec(app, "INSERT INTO kt VALUES('a'), (CAST(X'80' AS TEXT)), ('\u00e9'), ('\u4e2d'), ('z')"), 0, "invalid UTF-8 keys");
		List<String> textKeys = Arrays.asList("61", "7A", "80", "C3A9", "E4B8AD");
		eq(pageByKey(srv, "kt", true), textKeys, "dump: TEXT keys as bytes page every row once");
		check(!pageByKey(srv, "kt", false).equals(textKeys), "dump: as a String they do not");
		eq(Helper.exec(app, "DELETE FROM kt"), 0, "empty the TEXT key table");
		eq(Helper.exec(app, "INSERT INTO kt VALUES('a'), (CAST(X'FF' AS TEXT)), (CAST(X'FF01' AS TEXT)), (CAST(X'FF02' AS TEXT))"), 0,
				"keys that read back as the same String");
		eq(pageByKey(srv, "kt", true), Arrays.asList("61", "FF", "FF01", "FF02"), "dump: and those too, with no loop");
		eq(pageByKey(srv, "kt", false).size(), 20, "dump: as a String they loop");
		eq(plan(srv, "SELECT k FROM kt WHERE k > CAST(? AS TEXT) COLLATE \"BINARY\" ORDER BY k COLLATE \"BINARY\"", new Object[]{new byte[]{97}}),
				"SEARCH kt USING PRIMARY KEY (k>?)", "dump: a TEXT key bound as its bytes still seeks");
		eq(Helper.exec(app, "DROP TABLE kt"), 0, "drop the TEXT key table");
		// a BLOB key over 1 KiB is read whole with the statement limit, not cut at the 1 KiB BLOB limit of query
		eq(Helper.exec(app, "CREATE TABLE kb(h BLOB PRIMARY KEY, v) WITHOUT ROWID"), 0, "a BLOB key");
		eq(Helper.exec(app, "INSERT INTO kb VALUES(randomblob(2048), 1)"), 0, "a 2 KiB key");
		r = query(srv, "SELECT h FROM kb", new Object[0], 0, 1000, 4 << 20, 4 << 20, 8 << 20, FAR);
		eq(r.truncated, 0L, "dump: a 2 KiB key is whole");
		eq(((byte[]) r.rows.get(0)[0]).length, 2048, "dump: all of it");
		eq(Helper.exec(app, "DROP TABLE kb"), 0, "drop the BLOB key table");
		// PRIMARY KEY(a, b DESC): a page reads in the index's directions, one query a column, each a SEARCH and none
		// sorting; a row value in one direction sorted each run of equal a, past the non-WAL cap on a big run
		eq(Helper.exec(app, "CREATE TABLE mk(a, b, PRIMARY KEY(a, b DESC)) WITHOUT ROWID"), 0, "a mixed-direction key");
		eq(Helper.exec(app, "INSERT INTO mk VALUES(1, 1), (1, 2), (1, 3), (2, 1), (2, 5)"), 0, "mixed-direction rows");
		r = query(srv, "SELECT x.name, x.coll, x.desc FROM pragma_index_list(?) AS l, pragma_index_xinfo(l.name) AS x "
				+ "WHERE l.origin = 'pk' AND x.key ORDER BY x.seqno", new Object[]{"mk"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(Arrays.asList(r.rows.get(1)), Arrays.asList("b", "BINARY", 1L), "dump: the key's direction");
		String mkOrder = " ORDER BY \"a\" COLLATE \"BINARY\", \"b\" COLLATE \"BINARY\" DESC";
		String mkRun = "SELECT a, b FROM \"mk\" WHERE \"a\" = ? COLLATE \"BINARY\" AND \"b\" < ? COLLATE \"BINARY\"" + mkOrder;
		String mkPast = "SELECT a, b FROM \"mk\" WHERE \"a\" > ? COLLATE \"BINARY\"" + mkOrder;
		eq(plan(srv, "SELECT a, b FROM \"mk\"" + mkOrder, new Object[0]), "SCAN mk", "dump: the first page reads the index in order");
		eq(plan(srv, mkRun, new Object[]{1L, 3L}), "SEARCH mk USING PRIMARY KEY (a=? AND b<?)", "dump: the rest of a run");
		eq(plan(srv, mkPast, new Object[]{1L}), "SEARCH mk USING PRIMARY KEY (a>?)", "dump: the rows past it");
		check(plan(srv, "SELECT a, b FROM mk WHERE (a, b) > (?, ?) ORDER BY a, b", new Object[]{1L, 3L}).contains("TEMP B-TREE"),
				"dump: a row value in one direction sorts");
		List<String> mkRows = new ArrayList<>();
		Object[] after = null;
		for (int i = 0; i < 20; i++) {
			List<Object[]> page = new ArrayList<>();
			if (after == null) {
				page.addAll(query(srv, "SELECT a, b FROM \"mk\"" + mkOrder, new Object[0], 0, 1, 4096, 1024, MAX, FAR).rows);
			} else {
				page.addAll(query(srv, mkRun, after, 0, 1, 4096, 1024, MAX, FAR).rows);
				if (page.isEmpty())
					page.addAll(query(srv, mkPast, new Object[]{after[0]}, 0, 1, 4096, 1024, MAX, FAR).rows);
			}
			if (page.isEmpty())
				break;
			mkRows.add(page.get(0)[0] + "," + page.get(0)[1]);
			after = page.get(0);
		}
		eq(mkRows, Arrays.asList("1,3", "1,2", "1,1", "2,5", "2,1"), "dump: a mixed-direction key pages every row once, in index order");
		eq(Helper.exec(app, "DROP TABLE mk"), 0, "drop the mixed-direction table");
		r = q(srv, "SELECT 'INSERT INTO \"lines\" VALUES(' || quote(\"id\") || ',' || quote(\"pid\") || ',' || quote(\"x\") || ');' "
				+ "FROM \"lines\" ORDER BY _rowid_");
		eq(r.rows.get(0)[0], "INSERT INTO \"lines\" VALUES(1,NULL,0.1);", "dump: quote() keeps 0.1");
		eq(r.rows.get(1)[0], "INSERT INTO \"lines\" VALUES(2,NULL,1.0e+300);", "dump: and 1e300");
		r = q(srv, "SELECT 0, CAST(quote(x) AS REAL) = x FROM lines");
		eq(r.rows.get(0)[1], 1L, "dump: a quoted REAL reads back the same");
		// dump: TEXT with a NUL, which quote() cuts, is written as its bytes cast to TEXT (CodeRabbit on #2323); export's
		// sqlLiteral writes the same form, which reads back as the same value
		r = q(srv, "SELECT CASE WHEN typeof(v) = 'text' AND instr(v, char(0)) THEN 'CAST(X''' || hex(v) || ''' AS TEXT)' "
				+ "ELSE quote(v) END, quote(v) FROM (SELECT 'a' || char(0) || 'b' AS v)");
		eq(r.rows.get(0)[0], "CAST(X'610062' AS TEXT)", "dump: a NUL in TEXT is kept");
		eq(r.rows.get(0)[1], "'a'", "dump: quote() alone cuts at the NUL");
		r = q(srv, "SELECT CAST(X'610062' AS TEXT) = 'a' || char(0) || 'b', typeof(CAST(X'610062' AS TEXT))");
		eq(r.rows.get(0)[0], 1L, "dump: the cast reads back the same");
		eq(r.rows.get(0)[1], "text", "dump: as TEXT");
		r = query(srv, "SELECT name FROM sqlite_master WHERE type = 'table' AND name COLLATE NOCASE IN (?)", new Object[]{"LINES"}, 0, 100,
				4096, 1024, MAX, FAR);
		eq(r.rows.get(0)[0], "lines", "dump: table is found without ASCII case, by its stored name");
		r = query(srv, "SELECT 1 FROM sqlite_master WHERE name = ? COLLATE NOCASE", new Object[]{"NOTES_PCODE"}, 0, 100, 4096, 1024, MAX, FAR);
		eq(r.rows.size(), 1, "lint: a suggested index name is checked against the schema without ASCII case");
		r = q(srv, "SELECT type, count(*), total(length(CAST(sql AS BLOB))) FROM sqlite_master GROUP BY type");
		check(r.rows.size() >= 2, "get_stats: schema objects by type");
		eq(refusal(srv, "SELECT data FROM sqlite_dbpage WHERE pgno = 1"), "1 no such table: sqlite_dbpage",
				"get_stats: this SQLite has no sqlite_dbpage, as requery's may not");
		String[] ex = NativeBridge.suggestIndexes(srv, "SELECT * FROM lines WHERE x = 1; SELECT id FROM notes WHERE pcode = 'a'"
				.getBytes(StandardCharsets.UTF_8), 0, FAR);
		eq(ex.length, 7, "suggest_indexes: candidates, then sql, indexes and plan for two statements");
		check(ex[2] != null && ex[2].contains("CREATE INDEX") && ex[2].contains("lines(x)"), "suggest_indexes: an index on lines(x): " + ex[2]);
		eq(ex[5], null, "suggest_indexes: notes_pcode already covers the second");
		check(ex[6] != null && ex[6].contains("notes_pcode"), "suggest_indexes: its plan uses it: " + ex[6]);
		try {
			NativeBridge.suggestIndexes(srv, "SELECT 1\0".getBytes(StandardCharsets.UTF_8), 0, FAR);
			check(false, "suggest_indexes: a NUL was accepted");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 1, "suggest_indexes: a NUL is refused");
		}
		try {
			NativeBridge.suggestIndexes(srv, "SELECT 1".getBytes(StandardCharsets.UTF_8), 0, 1);
			check(false, "suggest_indexes: ran past its deadline");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 9, "suggest_indexes: the deadline is SQLITE_INTERRUPT");
		}
		eq(((String[]) NativeBridge.connections()[1]).length, 1, "suggest_indexes: expert's connections are not listed");
		// sample 100: the statistics show a scan of two rows is cheap, so no index is suggested for lines(x)
		ex = NativeBridge.suggestIndexes(srv, "SELECT * FROM lines WHERE x = 1".getBytes(StandardCharsets.UTF_8), 100, FAR);
		eq(ex[2], null, "suggest_indexes: sampling changes the estimate");

		NativeBridge.close(srv);

		// a writable connection refuses transactions too (ADFA-7298), so the app is never locked out
		long w = NativeBridge.openServer(bytes, true);
		for (String sql : new String[]{"BEGIN", "BEGIN IMMEDIATE", "SAVEPOINT s"}) {
			eq(codeOf(w, sql, new Object[0], FAR), 23, "writable: " + sql + " refused: SQLITE_AUTH");
			eq(execCode(w, sql, new Object[0], FAR), 23, "writable execute: " + sql + " refused: SQLITE_AUTH");
			eq(Helper.exec(app, "INSERT INTO t(id) VALUES(4244)"), 0, "the app can write after a writable " + sql);
			Helper.exec(app, "DELETE FROM t WHERE id = 4244");
		}
		q(w, "INSERT INTO t(id) VALUES(4245)");
		eq(q(w, "SELECT count(*) FROM t WHERE id = 4245").rows.get(0)[0], 1L, "an autocommit insert on the writable connection stays");
		// a rollback the backstop cannot make is the query's error, not a lock held in silence. The
		// transactions below are opened past the authorizer, removed here, as a hole in it would leave one.
		eq(Helper.denyTransactions(w, false), 0, "the server's authorizer removed");
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the query path");
		eq(Helper.denyTransactions(w, true), 0, "an authorizer that refuses ROLLBACK");
		eq(refusal(w, "SELECT 1"), "23 a transaction was left open and rolling it back failed: not authorized",
				"the failed rollback is reported");
		eq(Helper.exec(app, "INSERT INTO t(id) VALUES(4246)"), 5, "the app is still locked out: SQLITE_BUSY");
		eq(Helper.denyTransactions(w, false), 0, "the authorizer cleared");
		eq(refusal(w, "SELECT 1"), null, "the next query rolls it back");
		eq(Helper.exec(app, "INSERT INTO t(id) VALUES(4246)"), 0, "the app can write again");
		Helper.exec(app, "DELETE FROM t WHERE id = 4246");

		// the backstop also runs when the query fails before it starts: a transaction opened outside the
		// query path (sqlite3_exec on the handle, as above) is rolled back by each early return
		String[][] early = {{"SELEKT 1", "1"}, {"SELECT 1; SELECT 2", "1"}, {"SELECT 1\0", "1"}, {"SELECT * FROM no_such_table", "1"}};
		for (String[] c : early) {
			eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the query path before " + c[0]);
			eq(Helper.autocommit(w), 0, "it is open");
			eq(codeOf(w, c[0], new Object[0], FAR), Integer.parseInt(c[1]), "the original error is kept: " + c[0]);
			eq(Helper.autocommit(w), 1, "rolled back after a failed prepare: " + c[0]);
		}
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the query path before a past deadline");
		eq(codeOf(w, "SELECT 1", new Object[0], System.currentTimeMillis() - 1), 9, "a deadline already past: SQLITE_INTERRUPT");
		eq(Helper.autocommit(w), 1, "rolled back after a deadline already past");
		// a rollback that fails does not replace the original error
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the query path, rollback to be refused");
		eq(Helper.denyTransactions(w, true), 0, "an authorizer that refuses ROLLBACK, again");
		eq(refusal(w, "SELEKT 1").startsWith("1 "), true, "the syntax error, not the rollback failure, is reported");
		eq(Helper.autocommit(w), 0, "the refused rollback left it open");
		eq(Helper.denyTransactions(w, false), 0, "the authorizer cleared, again");
		eq(refusal(w, "SELECT 1"), null, "the next query rolls it back, again");
		eq(Helper.autocommit(w), 1, "closed");
		// the backstop runs after execute too, and keeps execute's own error
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the execute path");
		eq(execCode(w, "UPDATE t SET id = id WHERE id = -1; SELECT 1", new Object[0], FAR), 1, "execute's own error is kept");
		eq(Helper.autocommit(w), 1, "rolled back after a failed execute");
		// #2332 review: a write is not run inside a transaction left open, which the backstop after it would
		// roll back once the call had reported the write; that transaction is rolled back first
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the execute path, before a write");
		eq(execRefusal(w, "INSERT INTO t(id) VALUES(4247)"), null, "execute writes");
		eq(Helper.autocommit(w), 1, "closed after the write");
		long seen = NativeBridge.openServer(bytes, false);
		eq(q(seen, "SELECT count(*) FROM t WHERE id = 4247").rows.get(0)[0], 1L, "and the write was committed, as reported");
		NativeBridge.close(seen);
		Helper.exec(app, "DELETE FROM t WHERE id = 4247");
		eq(Helper.exec(w, "BEGIN IMMEDIATE"), 0, "a transaction opened outside the execute path, rollback to be refused");
		eq(Helper.denyTransactions(w, true), 0, "an authorizer that refuses ROLLBACK, for execute");
		eq(execRefusal(w, "DELETE FROM t WHERE id = -1"), "23 a transaction was left open and rolling it back failed: not authorized",
				"execute reports the failed rollback");
		eq(Helper.denyTransactions(w, false), 0, "the authorizer cleared, for execute");
		eq(execRefusal(w, "DELETE FROM t WHERE id = -1"), null, "the next execute rolls it back");
		eq(Helper.autocommit(w), 1, "closed, after execute");
		NativeBridge.close(w);
		Helper.exec(app, "DELETE FROM t WHERE id = 4245");

		execute(dir, path, app);

		lockWaits(dir);
		unfinishedWrites(dir);
		vacuumRows(dir);

		utf16Keys(dir);
		tableAccess(dir);
		changedRows(dir);
		expressions(dir);
		undo(dir);
		pausesAndLocks(dir);
		nonWalCap(dir, path);
		interruptStopsARunningQuery(dir);
		cancelBeforeFirstStep(dir);

		try {
			NativeBridge.openServer(dir.resolve("none.db").toString().getBytes(StandardCharsets.UTF_8), false);
			check(false, "missing file");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 14, "SQLITE_CANTOPEN");
		}

		eq(Helper.close(app), 0, "close the app connection");
		eq(((String[]) NativeBridge.connections()[1]).length, 0, "all freed");
		System.out.println(checks + " checks, " + failures + " failures");
		System.exit(failures == 0 ? 0 : 1);
	}

	/** The tables a statement uses, as breakpoints see them (ADFA-7872): "verb table[ in view or trigger]", sorted. */
	static List<String> access(long app, String sql) throws Exception {
		return access(app, sql, false);
	}

	static List<String> access(long app, String sql, boolean columns) throws Exception {
		String[] verbs = {"read", "insert", "update", "delete", "create", "drop", "alter"};
		Object[] ret = NativeBridge.tableAccess(app, sql);
		String[] names = (String[]) ret[1];
		List<String> found = new ArrayList<>();
		for (int i = 0; i < names.length / 3; i++) {
			String column = columns && names[i * 3 + 1] != null ? "." + names[i * 3 + 1] : "";
			String use = verbs[((int[]) ret[0])[i]] + " " + names[i * 3] + column + (names[i * 3 + 2] == null ? "" : " in " + names[i * 3 + 2]);
			if (columns || !found.contains(use))
				found.add(use);
		}
		found.sort(null);
		return found;
	}

	/**
	 * Returns once another connection has held path's SHARED lock (a read, on a database not in WAL mode) for 20 ms: a probe's BEGIN EXCLUSIVE, with no busy timeout, then fails with SQLITE_BUSY at every try. A read that long is not a statement's schema check but the long read itself.
	 */
	static void awaitLongRead(String path) throws InterruptedException {
		long probe = Helper.open(path);
		try {
			long giveUp = System.currentTimeMillis() + 5000, busySince = 0;
			while (System.currentTimeMillis() < giveUp) {
				if (Helper.exec(probe, "BEGIN EXCLUSIVE") == 5) {
					if (busySince == 0)
						busySince = System.currentTimeMillis();
					if (System.currentTimeMillis() - busySince >= 20)
						return;
				} else {
					Helper.exec(probe, "ROLLBACK");
					busySince = 0;
				}
				Thread.sleep(1);
			}
			check(false, "no read took the database's SHARED lock within 5 s");
		} finally {
			Helper.close(probe);
		}
	}

	/**
	 * ADFA-7558 F957: a cancel that lands after bridge_query's check of the flag and before the first step still cancels a statement too short to reach the progress handler; SQLite drops an interrupt that comes before a statement starts. The SQL marker makes the test build's hook (SQLITEDBG_JNI_TEST) call interrupt at exactly that point, so no race is needed.
	 */
	static void cancelBeforeFirstStep(Path dir) throws Exception {
		String path = dir.resolve("cancel-first-step.db").toString();
		long app = Helper.open(path);
		eq(Helper.exec(app, "CREATE TABLE t(id INTEGER)"), 0, "first step: create");
		long srv = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), false);
		try {
			Result r = q(srv, "/*cancel-before-first-step*/ SELECT 1");
			check(false, "a cancel just before the first step was lost: the query returned " + r.rows.size() + " row(s)");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 9, "a cancel just before the first step: SQLITE_INTERRUPT");
			check(e.getMessage().contains("cancelled"), "the message says cancelled: " + e.getMessage());
		}
		eq(NativeBridge.interrupt(srv), false, "the cancelled call is gone");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "the next query is not cancelled");
		// One that finishes with no row has nothing to stop and keeps its (empty) result.
		eq(q(srv, "/*cancel-before-first-step*/ SELECT id FROM t").rows.size(), 0, "a late cancel of a statement with no row");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "and the query after it is not cancelled");
		NativeBridge.close(srv);
		Helper.close(app);
	}

	static void changedRows(Path dir) throws Exception {
		long a = Helper.open(dir.resolve("changed.db").toString());
		eq(Helper.exec(a, "CREATE TABLE foo(a UNIQUE); CREATE TABLE log(m);"
				+ "CREATE TRIGGER tr AFTER DELETE ON foo BEGIN INSERT INTO log VALUES(old.a), (old.a); END"), 0, "changed rows: schema");
		eq(changes(a, "INSERT INTO foo VALUES(1), (2), (3)"), 3L, "changed rows: INSERT");
		eq(changes(a, "CREATE TABLE bar(c)"), -1L, "changed rows: not the INSERT's count for a CREATE TABLE");
		eq(changes(a, "SELECT a FROM foo"), -1L, "changed rows: nor for a SELECT");
		eq(changes(a, "WITH w AS (SELECT 1) SELECT * FROM w"), -1L, "changed rows: nor for a SELECT that starts with WITH");
		eq(changes(a, " /* h\u00e9 */ with w AS (SELECT 7 AS x UNION SELECT 8) INSERT INTO foo SELECT x FROM w"), 2L,
				"changed rows: an INSERT that starts with WITH");
		eq(changes(a, "UPDATE foo SET a = a WHERE a > 90"), 0L, "changed rows: none");
		eq(changes(a, "INSERT OR IGNORE INTO foo VALUES(1), (4)"), 1L, "changed rows: without those ignored");
		eq(changes(a, "REPLACE INTO foo VALUES(1)"), 1L, "changed rows: REPLACE");
		eq(changes(a, "DELETE FROM foo WHERE a < 3 RETURNING a"), 2L, "changed rows: without the trigger's");
		eq(NativeBridge.changedRows(12345, "DELETE FROM foo".getBytes(StandardCharsets.UTF_8)), -1L, "changed rows: an unknown connection");
		eq(Helper.close(a), 0, "changed rows: close, so no statement was left open");
	}

	/** Runs sql as the app and returns the rows it changed, as a breakpoint's min_rows and max_rows see them (ADFA-7872). */
	static long changes(long app, String sql) throws Exception {
		eq(Helper.exec(app, sql), 0, "changed rows: run " + sql);
		return NativeBridge.changedRows(app, sql.getBytes(StandardCharsets.UTF_8));
	}

	static void check(boolean ok, String what) {
		checks++;
		if (!ok) {
			failures++;
			System.out.println("FAIL " + what);
		}
	}

	static int codeOf(long h, String sql, Object[] args, long deadline) {
		try {
			query(h, sql, args, 0, 100, 4096, 1024, MAX, deadline);
			return 0;
		} catch (DebugEngineException e) {
			return e.sqliteCode;
		}
	}

	/** A table's columns through the SQL of TableConditionCheck. */
	static String columnNames(String path, String table) throws Exception {
		long srv = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), false);
		try {
			StringBuilder names = new StringBuilder();
			for (Object[] row : q(srv, "SELECT name FROM pragma_table_xinfo(?) ORDER BY cid", table).rows)
				names.append(row[0]).append(' ');
			return names.toString().trim();
		} finally {
			NativeBridge.close(srv);
		}
	}

	/** The same with each column: "verb table.column[ in view or trigger]". */
	static List<String> columns(long app, String sql) throws Exception {
		return access(app, sql, true);
	}

	static String columnType(long app, String table, String column) {
		return NativeBridge.columnType(app, table.getBytes(StandardCharsets.UTF_8), column.getBytes(StandardCharsets.UTF_8));
	}

	static long[] counts(Object[] r) {
		return (long[]) r[4];
	}

	/** A column's value in dump's INSERT from a UTF-8 database, as DatabaseTools.dumpValue writes it. */
	static String dumpValue(String column) {
		String c = "\"" + column + "\"";
		return "CASE WHEN typeof(" + c + ") = 'text' AND instr(" + c + ", char(0)) THEN 'CAST(X''' || hex(" + c + ") || ''' AS TEXT)' "
				+ "ELSE quote(" + c + ") END";
	}

	static void eq(Object a, Object b, String what) {
		check(Objects.equals(a, b), what + ": " + show(a) + " vs " + show(b));
	}

	static String evaluate(long app, String expression, Object... args) {
		try {
			return String.valueOf(NativeBridge.evaluate(app, "SELECT (" + expression + "\n) IS TRUE", args));
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	static long exec(long h, String sql, Object... args) throws DebugEngineException {
		return counts(run(h, sql, null, 1000, 4096, 1024, MAX, FAR, args))[0];
	}

	static int execCode(long h, String sql, Object[] args, long deadline) {
		try {
			NativeBridge.execute(h, sql, args, null, 1000, 4096, 1024, MAX, deadline);
			return 0;
		} catch (DebugEngineException e) {
			return e.sqliteCode;
		}
	}

	/** "code message" of the refusal, or null when the statement ran. */
	static String execRefusal(long h, String sql) {
		try {
			NativeBridge.execute(h, sql, new Object[0], null, 1000, 4096, 1024, MAX, FAR);
			return null;
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	/** ADFA-7298: execute on a writable server connection. */
	static void execute(Path dir, String path, long app) throws Exception {
		long w = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), true);
		long r = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), false);

		// a write reports its own change count, and the app sees it
		eq(exec(w, "INSERT INTO t(id, s) VALUES(?, ?), (?, ?)", 6001L, "a", 6002L, "b"), 2L, "insert 2: changes 2");
		eq(exec(w, "UPDATE t SET s = ? WHERE id >= ?", "z", 6001L), 2L, "update 2: changes 2");
		eq(exec(w, "DELETE FROM t WHERE id = :id", 6001L), 1L, "delete 1, named parameter: changes 1");
		eq(exec(w, "DELETE FROM t WHERE id = -1"), 0L, "delete none: changes 0");
		// by name, as query binds (ADFA-7304: P2-2 and P2-3 met)
		byte[][] names = {"s".getBytes(StandardCharsets.UTF_8), ":id".getBytes(StandardCharsets.UTF_8)};
		eq(counts(run(w, "INSERT INTO t(id, s) VALUES(:id, @s)", names, 1000, 4096, 1024, MAX, FAR, "n", 6004L))[0], 1L,
				"execute binds by name: changes 1");
		eq(q(r, "SELECT count(*) FROM t WHERE id = 6004 AND s = 'n'").rows.get(0)[0], 1L, "each value went to its own parameter");
		try {
			NativeBridge.execute(w, "DELETE FROM t WHERE id = :id", new Object[]{6004L}, new byte[][]{"idd".getBytes(StandardCharsets.UTF_8)},
					1000, 4096, 1024, MAX, FAR);
			check(false, "execute ran with a misspelt name");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 25, "execute: a misspelt name is SQLITE_RANGE, nothing run");
		}
		eq(q(r, "SELECT count(*) FROM t WHERE id = 6004").rows.get(0)[0], 1L, "and the row is still there");
		Helper.exec(app, "DELETE FROM t WHERE id = 6004 OR s = '6004'");
		// a statement that changes no row reports 0, not the previous write's count (sqlite3_changes64 keeps it)
		eq(exec(w, "UPDATE t SET s = 'y' WHERE id = 6002"), 1L, "update 1");
		eq(exec(w, "CREATE TABLE ex(a)"), 0L, "CREATE TABLE: changes 0, not the update's 1");
		eq(exec(w, "PRAGMA user_version = 7"), 0L, "a PRAGMA that stores a value runs: changes 0");
		eq(q(r, "PRAGMA user_version").rows.get(0)[0], 7L, "and is stored");
		eq(exec(w, "PRAGMA user_version = 0"), 0L, "user_version back");
		eq(exec(w, "DROP TABLE ex"), 0L, "DROP TABLE: changes 0");
		// RETURNING rows come back as query's do (ADFA-7304)
		Object[] ret = run(w, "INSERT INTO t(id) VALUES(6003) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
		eq(counts(ret)[0], 1L, "INSERT ... RETURNING: changes 1");
		eq(Arrays.asList(rowsOf(ret).columns), Arrays.asList("id"), "its RETURNING column");
		eq(rowsOf(ret).rows.size(), 1, "one row");
		eq(rowsOf(ret).rows.get(0)[0], 6003L, "the id it inserted");
		eq(counts(ret)[1], q(r, "SELECT rowid FROM t WHERE id = 6003").rows.get(0)[0], "and last_insert_rowid, its rowid");
		ret = run(w, "UPDATE t SET s = 'q' WHERE id = 6003", null, 1000, 4096, 1024, MAX, FAR);
		eq(rowsOf(ret).columns.length, 0, "without RETURNING: no columns");
		eq(rowsOf(ret).rows.size(), 0, "and no rows");
		returningCaps(w, r, app);
		eq(q(r, "SELECT count(*) FROM t WHERE id IN (6002, 6003)").rows.get(0)[0], 2L, "the writes are visible to a reader");
		eq(Helper.exec(app, "DELETE FROM t WHERE id IN (6002, 6003)"), 0, "the app's own connection writes after them");
		eq(Helper.autocommit(app), 1, "and the app's connection is in autocommit");

		// last_insert_rowid: the writable connection is cached, so SQLite's value outlives each statement
		eq(exec(w, "CREATE TABLE lr(a UNIQUE)"), 0L, "create lr");
		eq(exec(w, "CREATE TABLE lrw(a PRIMARY KEY) WITHOUT ROWID"), 0L, "create lrw");
		eq(rowid(w, "INSERT INTO lr VALUES(1)"), 1L, "INSERT reports its rowid");
		eq(rowid(w, "INSERT INTO lr VALUES(2)"), 2L, "the next INSERT reports the next rowid");
		eq(rowid(w, "UPDATE lr SET a = a + 10"), null, "an UPDATE after INSERTs reports null, not their rowid");
		eq(rowid(w, "INSERT INTO lr VALUES(3)"), 3L, "an INSERT again");
		eq(rowid(w, "INSERT INTO lrw VALUES(1)"), null, "INSERT into a WITHOUT ROWID table: null, not the previous rowid");
		eq(rowid(w, "INSERT INTO lr VALUES(4)"), 4L, "an INSERT again");
		eq(rowid(w, "INSERT OR IGNORE INTO lr VALUES(4)"), null, "INSERT OR IGNORE that inserts nothing: null");
		eq(rowid(w, "INSERT INTO lr VALUES(5), (6), (7)"), 7L, "a multi-row INSERT reports the last row's rowid");
		eq(rowid(w, "DELETE FROM lr"), null, "a DELETE reports null");
		// 0 and negative rowids are rowids like any other
		eq(rowid(w, "INSERT INTO lr(rowid, a) VALUES(0, 20)"), 0L, "an INSERT with rowid 0 reports 0, not null");
		eq(rowid(w, "INSERT INTO lr(rowid, a) VALUES(-5, 21)"), -5L, "an INSERT with a negative rowid reports it");
		eq(rowid(w, "DELETE FROM lr"), null, "a DELETE after them reports null");
		// SQLite restores the value when a trigger ends, so inserts made only by a trigger report null
		eq(exec(w, "CREATE TABLE lt(a)"), 0L, "create lt");
		eq(exec(w, "CREATE TRIGGER lt_up AFTER UPDATE ON lt BEGIN INSERT INTO lr VALUES(100); END"), 0L, "create trigger");
		eq(rowid(w, "INSERT INTO lt VALUES(1)"), 1L, "an INSERT with no trigger on it reports its rowid");
		eq(rowid(w, "UPDATE lt SET a = 2"), null, "an UPDATE whose trigger inserts a row reports null");
		eq(q(r, "SELECT count(*) FROM lr").rows.get(0)[0], 1L, "the trigger did insert");
		eq(exec(w, "DROP TABLE lt"), 0L, "drop lt");
		eq(exec(w, "DROP TABLE lr"), 0L, "drop lr");
		eq(exec(w, "DROP TABLE lrw"), 0L, "drop lrw");

		// a statement that does not write belongs to query
		eq(execRefusal(w, "SELECT 1"), "1 the statement does not write; run it with query", "a SELECT is refused");
		eq(execRefusal(w, "PRAGMA user_version"), "1 the statement does not write; run it with query", "a PRAGMA read is refused");
		// an EXPLAIN of a write is classed by the statement it explains: accepted, its rows returned, nothing written
		Object tBefore = q(r, "SELECT count(*) FROM t").rows.get(0)[0];
		Object[] ex = run(w, "EXPLAIN INSERT INTO t(id) VALUES(1)", null, 2, 4096, 1024, MAX, FAR);
		eq(rowsOf(ex).rows.size(), 2, "EXPLAIN of a write: 2 rows, the cap");
		check(rowsOf(ex).hasMore, "EXPLAIN of a write: has_more past the cap");
		eq(rowsOf(ex).columns[1], "opcode", "EXPLAIN of a write: its bytecode columns");
		eq(counts(ex)[0], 0L, "EXPLAIN of a write: changes 0");
		eq(counts(ex)[1], Long.MIN_VALUE, "EXPLAIN of a write: no last_insert_rowid");
		eq(q(r, "SELECT count(*) FROM t").rows.get(0)[0], tBefore, "EXPLAIN of a write: t unchanged");
		ex = run(w, "EXPLAIN QUERY PLAN UPDATE t SET s = 'e' WHERE s = 'never'", null, 1000, 4096, 1024, MAX, FAR);
		check(!rowsOf(ex).rows.isEmpty() && String.valueOf(rowsOf(ex).rows.get(0)[3]).matches("(SCAN|SEARCH) t\\b.*"),
				"EXPLAIN QUERY PLAN of a write: its plan rows: " + (rowsOf(ex).rows.isEmpty() ? "none" : show(rowsOf(ex).rows.get(0)[3])));
		check(!rowsOf(ex).hasMore, "EXPLAIN QUERY PLAN of a write: every plan row");
		eq(counts(ex)[0], 0L, "EXPLAIN QUERY PLAN of a write: changes 0");
		eq(counts(ex)[1], Long.MIN_VALUE, "EXPLAIN QUERY PLAN of a write: no last_insert_rowid");
		eq(q(r, "SELECT count(*) FROM t").rows.get(0)[0], tBefore, "EXPLAIN QUERY PLAN of a write: t unchanged");
		// one statement, the same argument rules as query
		eq(execRefusal(w, "DELETE FROM t WHERE id = -1; DELETE FROM t"),
				"1 the SQL holds more than one statement; run one statement per call", "a second statement");
		eq(q(r, "SELECT count(*) FROM t WHERE id = 1").rows.get(0)[0], 1L, "nothing deleted by the refused second statement");
		eq(execCode(w, "DELETE FROM t WHERE id = ?", new Object[0], FAR), 25, "a missing argument: SQLITE_RANGE");
		eq(execCode(w, "DELETE FROM t WHERE id = ?", new Object[]{1L, 2L}, FAR), 25, "an extra argument: SQLITE_RANGE");
		eq(execCode(w, "INSERT INTO nope VALUES(1)", new Object[0], FAR), 1, "an SQLite error: SQLITE_ERROR");
		eq(execCode(w, "COMMIT", new Object[0], FAR), 23, "COMMIT refused");
		eq(execCode(w, "ROLLBACK", new Object[0], FAR), 23, "ROLLBACK refused");
		eq(execCode(w, "PRAGMA journal_mode = DELETE", new Object[0], FAR), 23, "journal_mode change refused");
		eq(execCode(w, "PRAGMA busy_timeout = 60000", new Object[0], FAR), 23, "busy_timeout refused");
		// a PRAGMA that sets a value is refused before it changes anything (SQLite applies a flag while preparing)
		eq(exec(w, "CREATE TABLE pc(a INTEGER CHECK(a > 0))"), 0L, "a table with a CHECK");
		for (String sql : new String[]{"PRAGMA foreign_keys = OFF", "PRAGMA ignore_check_constraints = 1",
				"PRAGMA recursive_triggers = 1", "PRAGMA reverse_unordered_selects = 1", "PRAGMA cache_size = 1"}) {
			eq(execCode(w, sql, new Object[0], FAR), 23, sql + " refused: SQLITE_AUTH");
			eq(execCode(r, sql, new Object[0], FAR), 23, "read-only " + sql + " refused: SQLITE_AUTH");
		}
		eq(q(w, "PRAGMA ignore_check_constraints").rows.get(0)[0], 0L, "ignore_check_constraints is still 0");
		eq(execCode(w, "INSERT INTO pc VALUES(-1)", new Object[0], FAR), 19, "a CHECK violation still fails: SQLITE_CONSTRAINT");
		eq(q(w, "SELECT count(*) FROM pc").rows.get(0)[0], 0L, "and wrote nothing");
		eq(execCode(r, "PRAGMA user_version = 7", new Object[0], FAR), 23, "read-only user_version = 7 refused: SQLITE_AUTH");
		eq(q(r, "PRAGMA user_version").rows.get(0)[0], 0L, "and not stored");
		// reads that take a table, an index or a limit still run, on both
		for (long h : new long[]{w, r}) {
			eq(refusal(h, "PRAGMA table_info(pc)"), null, "table_info(pc)");
			eq(refusal(h, "PRAGMA index_list(pc)"), null, "index_list(pc)");
			eq(refusal(h, "PRAGMA quick_check"), null, "quick_check");
			eq(refusal(h, "PRAGMA integrity_check(3)"), null, "integrity_check(3)");
			eq(refusal(h, "SELECT * FROM pragma_table_info('pc')"), null, "pragma_table_info('pc')");
		}
		eq(q(r, "SELECT name FROM pragma_table_info('pc')").rows.get(0)[0], "a", "the columns of pc");
		eq(exec(w, "DROP TABLE pc"), 0L, "drop pc");
		// foreign keys are enforced on this connection, whatever the app's own connections do
		eq(exec(w, "CREATE TABLE fp(id INTEGER PRIMARY KEY)"), 0L, "create fp");
		eq(exec(w, "CREATE TABLE fc(id INTEGER PRIMARY KEY, p INTEGER REFERENCES fp(id) ON DELETE CASCADE)"), 0L, "create fc");
		eq(exec(w, "INSERT INTO fp VALUES(1)"), 1L, "a parent");
		eq(exec(w, "INSERT INTO fc VALUES(10, 1)"), 1L, "a child with its parent");
		eq(execRefusal(w, "INSERT INTO fc VALUES(11, 99)"), "19 FOREIGN KEY constraint failed", "a child with no parent is refused");
		eq(q(w, "SELECT count(*) FROM fc WHERE id = 11").rows.get(0)[0], 0L, "and nothing is written");
		eq(exec(w, "DELETE FROM fp WHERE id = 1"), 1L, "deleting the parent: changes 1, not the cascaded rows");
		eq(q(w, "SELECT count(*) FROM fc").rows.get(0)[0], 0L, "removes its children");
		eq(exec(w, "DROP TABLE fc"), 0L, "drop fc");
		eq(exec(w, "DROP TABLE fp"), 0L, "drop fp");
		eq(execCode(w, "DELETE FROM t WHERE id = -1", new Object[0], System.currentTimeMillis() - 1), 9, "a deadline already past");
		// a read-only connection still refuses a write through execute
		eq(execCode(r, "INSERT INTO t(id) VALUES(6004)", new Object[0], FAR), 23, "read-only connection: SQLITE_AUTH");
		eq(q(r, "SELECT count(*) FROM t WHERE id = 6004").rows.get(0)[0], 0L, "nothing written through a read-only connection");
		NativeBridge.close(r);
		NativeBridge.close(w);

		// a long write is stopped after the 1.5 s cap, in WAL mode too, and rolled back, so the app's write never fails
		for (String mode : new String[]{"DELETE", "WAL"}) {
			String p = dir.resolve("cap-" + mode + ".db").toString();
			long a = Helper.open(p);
			eq(Helper.busyTimeout(a, 2500), 0, mode + ": the app's busy timeout");
			eq(Helper.exec(a, "PRAGMA journal_mode=" + mode), 0, mode + ": mode");
			eq(Helper.exec(a, "CREATE TABLE t(id INTEGER)"), 0, mode + ": create");
			eq(Helper.exec(a, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<300) INSERT INTO t SELECT x FROM c"), 0,
					mode + ": insert");
			eq(Helper.exec(a, "CREATE TABLE sentinel(id INTEGER)"), 0, mode + ": create sentinel");
			long sw = NativeBridge.openServer(p.getBytes(StandardCharsets.UTF_8), true);
			Ran ran = new Ran();
			Thread th = new Thread(() -> {
				long t = System.currentTimeMillis();
				try {
					// The -1 row is inserted first: SQLite runs UNION ALL's left side first and inserts each row as it
					// comes, as sentinel has no trigger and the SELECT does not read it. Then far more work than 1.5 s,
					// a cross join of t four times over, matching nothing. So the stopped write has a row to roll back.
					NativeBridge.execute(sw, "INSERT INTO sentinel SELECT -1 UNION ALL "
							+ "SELECT a.id FROM t a, t b, t c, t d WHERE a.id + b.id + c.id + d.id < 0", new Object[0], null,
							1000, 4096, 1024, MAX, System.currentTimeMillis() + 8000);
				} catch (DebugEngineException e) {
					ran.code = e.sqliteCode;
					ran.message = e.getMessage();
				}
				ran.ms = System.currentTimeMillis() - t;
			});
			th.start();
			Thread.sleep(300);
			long t0 = System.currentTimeMillis();
			eq(Helper.exec(a, "INSERT INTO t(id) VALUES(7001)"), 0, mode + ": the app commits during a long server write");
			long commitMs = System.currentTimeMillis() - t0;
			th.join();
			check(commitMs < 2500, mode + ": the commit waited " + commitMs + " ms, under the busy timeout");
			eq(ran.code, 9, mode + ": the long write was interrupted: SQLITE_INTERRUPT");
			check(ran.message != null && ran.message.contains("rolled back") && ran.message.contains("fewer rows"),
					mode + ": the message says why and what to do: " + ran.message);
			check(ran.ms >= 1400 && ran.ms < 2500, mode + ": the write stopped after " + ran.ms + " ms, near the 1500 ms cap");
			long rr = NativeBridge.openServer(p.getBytes(StandardCharsets.UTF_8), false);
			eq(q(rr, "SELECT count(*) FROM sentinel").rows.get(0)[0], 0L, mode + ": the stopped write's -1 row was rolled back");
			eq(q(rr, "SELECT count(*) FROM t WHERE id = 7001").rows.get(0)[0], 1L, mode + ": the app's write is there");
			NativeBridge.close(rr);
			NativeBridge.close(sw);
			Helper.close(a);
		}
	}

	/** Runs execute on its own thread; its outcome lands in out. */
	static Thread executeAsync(long h, String sql, long deadline, Ran out) {
		Thread th = new Thread(() -> {
			long t = System.currentTimeMillis();
			try {
				out.changes = counts(run(h, sql, null, 1000, 4096, 1024, MAX, deadline))[0];
			} catch (DebugEngineException e) {
				out.code = e.sqliteCode;
				out.message = e.getMessage();
			}
			out.ms = System.currentTimeMillis() - t;
		});
		th.start();
		return th;
	}

	static String explain(long empty, String expression) {
		String sql = "EXPLAIN SELECT (" + expression + "\n) IS TRUE";
		try {
			NativeBridge.query(empty, sql, expression.contains("?1") ? new Object[1] : new Object[0], null, 0, 1, 16, 0, 1024,
					System.currentTimeMillis() + 5000);
			return "none";
		} catch (DebugEngineException e) {
			return e.getMessage();
		}
	}

	/** A breakpoint's condition on the values of a statement, on the app's own connection (ADFA-7872). */
	static void expressions(Path dir) throws Exception {
		long a = Helper.open(dir.resolve("expressions.db").toString());
		eq(Helper.exec(a, "CREATE TABLE foo(id INTEGER PRIMARY KEY, \"h\u00e9 llo\" VARCHAR(9), c); CREATE VIEW v AS SELECT id FROM foo;"
				+ "INSERT INTO foo VALUES(3, 'x', 4), (5, 'y', 6)"), 0, "expression: schema");
		eq(evaluate(a, "?1 > 100 AND ?2 = 'h\u00e9' AND ?3 IS NULL AND length(?4) = 2", 101L, "h\u00e9", null, new byte[2]), "true",
				"expression: every type");
		eq(evaluate(a, "?1 > 100", 100L), "false", "expression: false");
		eq(evaluate(a, "?1 > 100", new Object[]{null}), "false", "expression: NULL is not true");
		eq(evaluate(a, "?1", 0.5), "true", "expression: a fraction is true");
		eq(evaluate(a, "changes() = 2 AND last_insert_rowid() = 5"), "true", "expression: the app's counts");
		eq(evaluate(a, "'index_' = ?1", "index_"), "true", "expression: a word that makes other calls read the schema");
		eq(evaluate(a, "?1 IN foo", 3L).startsWith("23 "), true, "expression: no table");
		eq(evaluate(a, "nope(?1)", 3L), "1 no such function: nope", "expression: a function the app lacks");
		eq(evaluate(a, "abs(-9223372036854775808)"), "1 integer overflow", "expression: an error as it runs");
		eq(evaluate(a, "?1 = 1", 1L, 2L).contains("1 parameter(s) but 2"), true, "expression: a value too many");
		// As late as can be: nothing of the app's is interrupted.
		NativeBridge.interruptApp(a);
		eq(Helper.exec(a, "INSERT INTO foo SELECT id + 10, 'z', c FROM foo"), 0, "expression: an interrupt does not outlast it");
		eq(evaluate(12345, "1").startsWith("12 "), true, "expression: an unknown connection");
		eq(Helper.exec(a, "BEGIN; INSERT INTO foo VALUES(7, 'z', 8)"), 0, "expression: the app can write again");
		eq(Helper.exec(a, "COMMIT"), 0, "expression: and commit");
		eq(columnType(a, "foo", "ID"), "INTEGER", "column type");
		eq(columnType(a, "foo", "h\u00e9 llo"), "VARCHAR(9)", "column type: other letters");
		eq(columnType(a, "foo", "c"), null, "column type: none");
		eq(columnType(a, "foo", "d"), null, "column type: no such column");
		eq(columnType(a, "v", "id"), null, "column type: a view's");
		eq(Helper.close(a), 0, "expression: close, so no statement was left open");

		// What set_breakpoint's check (ExpressionCheck) is told, in an empty database.
		long empty = NativeBridge.openServer(":memory:".getBytes(StandardCharsets.UTF_8), true);
		eq(explain(empty, "?1 > 100 AND abs(?1) % 10 = 0"), "none", "expression check: a good one");
		eq(explain(empty, "price > ?1"), "no such column: price", "expression check: a column");
		eq(explain(empty, "?1 IN foo"), "no such table: foo", "expression check: a table");
		eq(explain(empty, "nope(?1)"), "no such function: nope", "expression check: a function");
		eq(explain(empty, "?1 = 'a' COLLATE nope"), "no such collation sequence: nope", "expression check: a collation");
		eq(explain(empty, "?1 = 'a").startsWith("unrecognized token"), true, "expression check: an open quote");
		eq(explain(empty, "?1 = /* a").equals("none"), false, "expression check: an open comment");
		NativeBridge.close(empty);
	}

	static String insertRows(String table, long n) {
		return "INSERT INTO " + table + " WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<" + n + ") SELECT x FROM c";
	}

	/**
	 * ADFA-7558: interrupt stops a running read at once, far before its deadline, and leaves the connection usable; on an idle handle it does nothing, so the next query is not cancelled.
	 */
	static void interruptStopsARunningQuery(Path dir) throws Exception {
		String path = dir.resolve("cancel.db").toString();
		long app = Helper.open(path);
		eq(Helper.exec(app, "PRAGMA journal_mode=WAL"), 0, "cancel: WAL on, so no 1.5 s cap");
		eq(Helper.exec(app, "CREATE TABLE t(id INTEGER)"), 0, "cancel: create");
		eq(Helper.exec(app, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<300) INSERT INTO t SELECT x FROM c"), 0,
				"cancel: insert");
		long srv = NativeBridge.openServer(path.getBytes(StandardCharsets.UTF_8), false);
		eq(NativeBridge.interrupt(srv), false, "interrupt on an idle handle reaches no query");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "a query after an idle interrupt is not cancelled");

		Ran ran = new Ran();
		Thread th = longRead(srv, System.currentTimeMillis() + 30_000, ran);
		// Retry until the read has registered: an interrupt that finds no query does nothing, so a
		// slow start can't fail this, and the stop time is measured from the interrupt that landed.
		long until = System.currentTimeMillis() + 5_000;
		boolean landed = NativeBridge.interrupt(srv);
		while (!landed && System.currentTimeMillis() < until) {
			Thread.sleep(5);
			landed = NativeBridge.interrupt(srv);
		}
		long t0 = System.currentTimeMillis();
		eq(landed, true, "interrupt reaches the running query");
		th.join(5_000);
		long stopMs = System.currentTimeMillis() - t0;
		check(!th.isAlive(), "the cancelled read returned");
		eq(ran.code, 9, "cancelled: SQLITE_INTERRUPT");
		check(ran.message != null && ran.message.contains("cancelled") && !ran.message.contains("time limit"),
				"the message says cancelled: " + ran.message);
		check(stopMs < 1000, "the read stopped " + stopMs + " ms after the interrupt, not at its 30 s deadline");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "the connection is usable after a cancel");
		eq(NativeBridge.interrupt(srv), false, "interrupt after the query returned reaches nothing");
		eq(q(srv, "SELECT count(*) FROM t").rows.get(0)[0], 300L, "and a later query is not cancelled");

		// An interrupt reaches only the query running when it is called: one that found no query (false)
		// must not cancel the query that starts next, and none may outlive its query. Each round races one
		// interrupt against a query starting on another thread, then runs a query nobody interrupts.
		final long h = srv;
		final String medium = "SELECT count(*) FROM t a, t b";
		int missedButCancelled = 0, leaked = 0, cancelled = 0;
		java.util.Random random = new java.util.Random(7558);
		for (int i = 0; i < 1000; i++) {
			final Ran r = new Ran();
			Thread runner = new Thread(() -> {
				try {
					query(h, medium, new Object[0], 0, 10, 4096, 1024, MAX, FAR);
				} catch (DebugEngineException e) {
					r.code = e.sqliteCode;
					r.message = e.getMessage();
				}
			});
			runner.start();
			long spinUntil = System.nanoTime() + random.nextInt(300_000);
			while (System.nanoTime() < spinUntil)
				Thread.onSpinWait();
			boolean hit = NativeBridge.interrupt(srv);
			runner.join();
			if (r.code != 0) {
				if (r.code != 9 || !r.message.contains("cancelled"))
					check(false, "unexpected error during the race: " + r.code + " " + r.message);
				else if (!hit)
					missedButCancelled++;
				else
					cancelled++;
			}
			try {
				query(h, "SELECT 41 + 1", new Object[0], 0, 10, 4096, 1024, MAX, FAR);
			} catch (DebugEngineException e) {
				leaked++;
			}
		}
		eq(missedButCancelled, 0, "an interrupt that reached no query cancelled none (" + cancelled + " of 1000 were hit and cancelled)");
		eq(leaked, 0, "no interrupt outlived its query: the next query always ran");
		eq(q(srv, "SELECT 41 + 1").rows.get(0)[0], 42L, "usable after the race");
		NativeBridge.close(srv);
		Helper.close(app);
	}

	/**
	 * #2312 review: the waits for a lock around execute. The cap bounds the time a write holds the write lock, so a wait for the app's lock before that does not count, the wait to commit does, and a deadline that passes while preparing stops the write before it starts. Rollback-journal databases, where these waits happen.
	 */
	static void lockWaits(Path dir) throws Exception {
		String p = dir.resolve("waits.db").toString();
		byte[] bytes = p.getBytes(StandardCharsets.UTF_8);
		long a = Helper.open(p);
		eq(Helper.busyTimeout(a, 2500), 0, "waits: the app's busy timeout");
		eq(Helper.exec(a, "CREATE TABLE t(id INTEGER)"), 0, "waits: create");
		eq(Helper.exec(a, "CREATE TABLE w(x INTEGER)"), 0, "waits: create w");

		// A fresh connection reads the schema when it first prepares, which waits for the app's EXCLUSIVE lock.
		// The deadline passes meanwhile: the INSERT, too short for a progress callback, must not run.
		long fresh = NativeBridge.openServer(bytes, true);
		eq(Helper.exec(a, "BEGIN EXCLUSIVE"), 0, "waits: the app holds the EXCLUSIVE lock");
		Ran prep = new Ran();
		Thread th = executeAsync(fresh, "INSERT INTO t VALUES(8001)", System.currentTimeMillis() + 300, prep);
		Thread.sleep(800);
		eq(Helper.exec(a, "COMMIT"), 0, "waits: the app commits");
		th.join();
		check(prep.ms >= 700, "waits: preparing waited " + prep.ms + " ms for the app's lock");
		eq(prep.code, 9, "waits: the deadline passed while preparing: SQLITE_INTERRUPT");
		check(prep.message != null && prep.message.contains("while the statement waited to start"), "waits: the message: " + prep.message);
		NativeBridge.close(fresh);
		long r = NativeBridge.openServer(bytes, false);
		eq(q(r, "SELECT count(*) FROM t WHERE id = 8001").rows.get(0)[0], 0L, "waits: the INSERT did not run");

		// EXPLAIN answers from the schema last read, also of a write in execute; it is refreshed first (ADFA-7867).
		// A PRAGMA that needs no lock must not wait for that refresh.
		long wr = NativeBridge.openServer(bytes, true);
		String update = "EXPLAIN QUERY PLAN UPDATE w SET x = 1 WHERE x = 2";
		check(show(rowsOf(run(wr, update, null, 10, 4096, 1024, MAX, FAR)).rows.get(0)[3]).contains("SCAN"), "old schema: no index yet");
		eq(Helper.exec(a, "CREATE INDEX w_x ON w(x)"), 0, "old schema: the app adds the index");
		check(show(rowsOf(run(wr, update, null, 10, 4096, 1024, MAX, FAR)).rows.get(0)[3]).contains("w_x"), "old schema: execute plans with it");
		NativeBridge.close(wr);
		eq(Helper.exec(a, "BEGIN EXCLUSIVE"), 0, "old schema: the app holds the EXCLUSIVE lock");
		check(q(r, "PRAGMA compile_options").rows.size() > 0, "old schema: compile_options answers while the app holds the lock");
		check(refusal(r, "PRAGMA index_list(w)").contains("locked"), "old schema: index_list says the database is locked");
		eq(Helper.exec(a, "COMMIT"), 0, "old schema: the app commits");

		// The same for query: a read too short for a progress callback must not return rows once the deadline
		// passed while it prepared. The app commits only after the deadline, by the clock; the call started
		// before the deadline and lasted until the commit, so it passed the check before preparing and waited.
		long freshRead = NativeBridge.openServer(bytes, false);
		eq(Helper.exec(a, "BEGIN EXCLUSIVE"), 0, "waits: the app holds the EXCLUSIVE lock again");
		long readDeadline = System.currentTimeMillis() + 300;
		long[] readSpan = new long[2];
		String[] readOutcome = new String[1];
		Thread rt = new Thread(() -> {
			readSpan[0] = System.currentTimeMillis();
			try {
				query(freshRead, "SELECT count(*) FROM t", new Object[0], 0, 1000, 4096, 1024, MAX, readDeadline);
				readOutcome[0] = "rows";
			} catch (DebugEngineException e) {
				readOutcome[0] = e.sqliteCode + " " + e.getMessage();
			}
			readSpan[1] = System.currentTimeMillis();
		});
		rt.start();
		while (System.currentTimeMillis() < readDeadline + 200)
			Thread.sleep(20);
		long committedAt = System.currentTimeMillis();
		eq(Helper.exec(a, "COMMIT"), 0, "waits: the app commits");
		rt.join();
		check(readSpan[0] < readDeadline, "waits: the query started before its deadline (" + (readDeadline - readSpan[0]) + " ms left)");
		check(readSpan[1] >= committedAt, "waits: and preparing waited for the app's lock until it committed");
		eq(readOutcome[0], "9 the time limit passed while the query waited to start", "waits: a query whose deadline passed while preparing");
		NativeBridge.close(freshRead);

		// The app holds the write lock for about 1.5 s, then the write needs about 0.4 s: its cap starts once
		// it has the lock, so it is not stopped for time it spent waiting.
		long sw = NativeBridge.openServer(bytes, true);
		long n = rowsFor(sw, "w", 400);
		eq(Helper.exec(a, "BEGIN IMMEDIATE"), 0, "waits: the app holds the write lock");
		Ran waited = new Ran();
		th = executeAsync(sw, insertRows("w", n), System.currentTimeMillis() + 8000, waited);
		Thread.sleep(1500);
		eq(Helper.exec(a, "COMMIT"), 0, "waits: the app commits");
		th.join();
		eq(waited.message, null, "waits: a write that waited " + waited.ms + " ms for the lock is not stopped (" + n + " rows)");
		eq(waited.changes, n, "waits: and wrote its rows");
		check(waited.ms >= 1400, "waits: it did wait, " + waited.ms + " ms");
		eq(exec(sw, "DELETE FROM w"), n, "waits: empty w");

		// An app reader holds SHARED, so the write cannot commit: it is stopped at the cap, not after the 3 s
		// busy timeout, and rolled back, so the app's writes wait no longer than that.
		eq(Helper.exec(a, "BEGIN"), 0, "waits: the app opens a read");
		eq(Helper.exec(a, "SELECT count(*) FROM t"), 0, "waits: and holds SHARED");
		Ran commit = new Ran();
		th = executeAsync(sw, "INSERT INTO t VALUES(8002)", System.currentTimeMillis() + 8000, commit);
		Thread.sleep(2700);
		eq(Helper.exec(a, "COMMIT"), 0, "waits: the app ends its read");
		th.join();
		eq(commit.code, 9, "waits: the write waiting to commit was stopped: SQLITE_INTERRUPT");
		check(commit.message != null && commit.message.contains("rolled back") && commit.message.contains("finish reading"),
				"waits: the message says why: " + commit.message);
		check(commit.ms >= 1400 && commit.ms < 2400, "waits: it stopped after " + commit.ms + " ms, near the 1500 ms cap");
		eq(q(r, "SELECT count(*) FROM t WHERE id = 8002").rows.get(0)[0], 0L, "waits: and was rolled back");
		eq(Helper.exec(a, "INSERT INTO t VALUES(8003)"), 0, "waits: the app writes after it");
		eq(exec(sw, "INSERT INTO t VALUES(8004)"), 1L, "waits: and so does the next execute, with the busy timeout back");

		// A read's non-WAL cap also starts once it holds its lock: the app holds EXCLUSIVE for about 1.5 s,
		// then the read needs about 0.4 s. It reads t, so it takes the lock, and counts a recursive CTE.
		long m = 20000;
		for (;; m *= 4) {
			long t = System.nanoTime();
			q(r, readRows(m));
			long ms = (System.nanoTime() - t) / 1_000_000;
			if (ms >= 40) {
				m = Math.max(m, m * 400 / ms);
				break;
			}
		}
		eq(Helper.exec(a, "BEGIN EXCLUSIVE"), 0, "waits: the app holds the EXCLUSIVE lock again");
		Ran read = new Ran();
		String readSql = readRows(m);
		th = new Thread(() -> {
			long t = System.currentTimeMillis();
			try {
				query(r, readSql, new Object[0], 0, 100, 4096, 1024, MAX, System.currentTimeMillis() + 8000);
			} catch (DebugEngineException e) {
				read.code = e.sqliteCode;
				read.message = e.getMessage();
			}
			read.ms = System.currentTimeMillis() - t;
		});
		th.start();
		Thread.sleep(1500);
		eq(Helper.exec(a, "COMMIT"), 0, "waits: the app commits");
		th.join();
		eq(read.message, null, "waits: a read that waited " + read.ms + " ms for the lock is not stopped (" + m + " rows)");
		check(read.ms >= 1400, "waits: it did wait, " + read.ms + " ms");
		NativeBridge.close(r);
		NativeBridge.close(sw);
		eq(Helper.close(a), 0, "waits: close the app connection");
	}

	static Thread longRead(long h, long deadline, Ran out) {
		Thread th = new Thread(() -> {
			long t = System.currentTimeMillis();
			try {
				query(h, LONG_READ, new Object[0], 0, 100, 4096, 1024, MAX, deadline);
			} catch (DebugEngineException e) {
				out.code = e.sqliteCode;
				out.message = e.getMessage();
			}
			out.ms = System.currentTimeMillis() - t;
		});
		th.start();
		return th;
	}

	/** As query, with args bound by name when names is not null. */
	@SuppressWarnings("unchecked")
	static Result named(long h, String sql, Object[] args, String[] names, long offset, int maxRows, int maxText, int maxBlob,
			int maxTotal, long deadline) throws DebugEngineException {
		byte[][] nameBytes = null;
		if (names != null) {
			nameBytes = new byte[names.length][];
			for (int i = 0; i < names.length; i++)
				nameBytes[i] = names[i].getBytes(StandardCharsets.UTF_8);
		}
		Object[] r = NativeBridge.query(h, sql, args, nameBytes, offset, maxRows, maxText, maxBlob, maxTotal, deadline);
		Result out = new Result();
		out.columns = (String[]) r[0];
		out.rows = (List<Object[]>) r[1];
		long[] counts = (long[]) r[2];
		out.truncated = counts[0];
		out.hasMore = counts[1] != 0;
		eq(counts.length, 2 + (int) counts[0], "one index per cut cell");
		for (int i = 2; i < counts.length; i++)
			out.cut.add(counts[i]);
		out.declaredTypes = (String[]) r[3];
		eq(out.declaredTypes.length, out.columns.length, "one declared type per column");
		return out;
	}

	/** "code message" of a refused query with args bound by name, or null when it ran. */
	static String namedRefusal(long h, String sql, Object[] args, String[] names) {
		try {
			named(h, sql, args, names, 0, 100, 4096, 1024, MAX, FAR);
			return null;
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	/**
	 * ADFA-7379: whether the newest row event names a statement event in the buffer by its execution_id (offset 72), which is that statement event's seq (offset 8).
	 */
	/**
	 * The SQL of the STATEMENT event the newest ROW event names by execution_id, or null. The named event must be the newest STATEMENT before that row, and its seq must equal the id.
	 */
	static String newestRowStatementSql() {
		byte[] buf = new byte[1 << 20];
		long[] out = new long[4];
		NativeBridge.readEvents(0, buf, out);
		java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
		long lastSeq = 0, rowExec = 0, rowStatementSeq = 0;
		String lastSql = null, rowStatementSql = null;
		for (int at = 0; at < out[2]; at += b.getInt(at)) {
			int kind = b.getInt(at + 4);
			if (kind == 1) {
				lastSeq = b.getLong(at + 8);
				lastSql = new String(buf, at + 96, b.getInt(at + 52), StandardCharsets.UTF_8);
			}
			if (kind == 4) {
				rowExec = b.getLong(at + 72);
				rowStatementSeq = lastSeq;
				rowStatementSql = lastSql;
			}
		}
		return rowExec != 0 && rowExec == rowStatementSeq ? rowStatementSql : null;
	}

	/**
	 * ADFA-7136 acceptance criterion 5: on a database not in WAL mode, a long read does not hold up the app's commit past requery's 2500 ms busy timeout. And a WAL database keeps the call's deadline.
	 */
	static void nonWalCap(Path dir, String delPath) throws Exception {
		// DELETE mode: the app writes while the server read runs, with requery's busy timeout
		long app = Helper.open(delPath);
		eq(Helper.busyTimeout(app, 2500), 0, "the app's busy timeout");
		long srv = NativeBridge.openServer(delPath.getBytes(StandardCharsets.UTF_8), false);
		Ran del = new Ran();
		// 8 s stands in for the 50 s call deadline: without the cap the app's commit fails at 2.5 s, and this ends
		Thread th = longRead(srv, System.currentTimeMillis() + 8000, del);
		Thread.sleep(300);
		long t0 = System.currentTimeMillis();
		eq(Helper.exec(app, "INSERT INTO t(id) VALUES(5001)"), 0, "the app commits during a long read of a non-WAL database");
		long commitMs = System.currentTimeMillis() - t0;
		th.join();
		check(commitMs < 2500, "the commit waited " + commitMs + " ms, under the busy timeout");
		eq(del.code, 9, "the long read was interrupted: SQLITE_INTERRUPT");
		check(del.message != null && del.message.contains("not in WAL mode") && del.message.contains("LIMIT"),
				"the message says why and what to do: " + del.message);
		check(del.ms >= 1400 && del.ms < 2500, "the read stopped after " + del.ms + " ms, near the 1500 ms cap");
		eq(q(srv, "SELECT count(*) FROM t WHERE id = 5001").rows.get(0)[0], 1L, "the commit is visible, the connection usable");
		Helper.exec(app, "DELETE FROM t WHERE id = 5001");
		// a call whose own deadline is shorter than the cap keeps its own message
		Ran shorter = new Ran();
		longRead(srv, System.currentTimeMillis() + 400, shorter).join();
		eq(shorter.code, 9, "a 400 ms deadline: SQLITE_INTERRUPT");
		check(shorter.message != null && shorter.message.contains("time limit") && !shorter.message.contains("WAL"),
				"the call's own deadline is reported as such: " + shorter.message);
		// suggest_indexes with sampling reads the app's rows: the same cap, with a message about sampling. Without
		// sampling it reads no rows and has no cap. The cap, not the app's commit, is what stops sampling, so sampling
		// must still run at 1.5 s on any machine: the query below has 10 candidate indexes, and sampling reads and
		// sorts all 6,000,000 rows once for each. That took 55 s without the cap on a laptop (one index took 3.4 to
		// 5.5 s there, and under 1.5 s on a CI runner, which then finished inside the cap: CI run 48737096836).
		eq(Helper.exec(app, "CREATE TABLE big(a INTEGER, b INTEGER, c INTEGER)"), 0, "a big table");
		eq(Helper.exec(app, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 6000000) "
				+ "INSERT INTO big SELECT x % 1000, x % 977, x % 991 FROM c"), 0, "6,000,000 rows");
		byte[] tenIndexes = ("SELECT * FROM big w, big x, big y, big z WHERE w.a = 1 AND w.b > 2 AND x.b = w.c AND x.c > 3 "
				+ "AND y.c = x.a AND y.a > 4 AND z.a = y.b AND z.b = 5 AND z.c > 6").getBytes(StandardCharsets.UTF_8);
		Ran sampled = new Ran();
		Thread sampler = new Thread(() -> {
			long t = System.currentTimeMillis();
			try {
				NativeBridge.suggestIndexes(srv, tenIndexes, 100, System.currentTimeMillis() + 8000);
			} catch (DebugEngineException e) {
				sampled.code = e.sqliteCode;
				sampled.message = e.getMessage();
			}
			sampled.ms = System.currentTimeMillis() - t;
		});
		sampler.start();
		// the app commits while sampling reads, so the commit waits for the cap
		awaitLongRead(delPath);
		t0 = System.currentTimeMillis();
		eq(Helper.exec(app, "INSERT INTO t(id) VALUES(5002)"), 0, "the app commits while suggest_indexes samples");
		commitMs = System.currentTimeMillis() - t0;
		sampler.join();
		check(commitMs < 2500, "the commit waited " + commitMs + " ms, under the busy timeout");
		eq(sampled.code, 9, "sampling was interrupted: SQLITE_INTERRUPT");
		check(sampled.message != null && sampled.message.contains("not in WAL mode") && sampled.message.contains("lower sample"),
				"the message says why and what to do: " + sampled.message);
		check(sampled.ms < 2500, "sampling stopped after " + sampled.ms + " ms");
		String[] unsampled = NativeBridge.suggestIndexes(srv, tenIndexes, 0, System.currentTimeMillis() + 8000);
		check(unsampled[2] != null && unsampled[2].contains("big("), "without sampling: a suggestion, no cap: " + unsampled[2]);
		// ADFA-7558: interrupt reaches suggest_indexes too, and stops its sampling at once, not at the cap
		Ran stopped = new Ran();
		Thread analysis = new Thread(() -> {
			try {
				NativeBridge.suggestIndexes(srv, tenIndexes, 100, System.currentTimeMillis() + 8000);
			} catch (DebugEngineException e) {
				stopped.code = e.sqliteCode;
				stopped.message = e.getMessage();
			}
		});
		analysis.start();
		long tryUntil = System.currentTimeMillis() + 5_000;
		boolean reached = NativeBridge.interrupt(srv);
		while (!reached && analysis.isAlive() && System.currentTimeMillis() < tryUntil) {
			Thread.sleep(1);
			reached = NativeBridge.interrupt(srv);
		}
		long reachedAt = System.currentTimeMillis();
		analysis.join();
		long stopMs = System.currentTimeMillis() - reachedAt;
		eq(reached, true, "interrupt reaches a running suggest_indexes");
		eq(stopped.code, 9, "a cancelled analysis: SQLITE_INTERRUPT");
		check(stopped.message != null && stopped.message.contains("cancelled") && !stopped.message.contains("WAL"),
				"the message says cancelled, not the cap: " + stopped.message);
		check(stopMs < 1000, "the analysis stopped " + stopMs + " ms after the interrupt");
		eq(NativeBridge.interrupt(srv), false, "interrupt after the analysis returned reaches nothing");
		Helper.exec(app, "DELETE FROM t WHERE id = 5002");
		// dump (ADFA-7301) pages a table by key: a page near the end of the 6,000,000 rows seeks to the last row's rowid.
		// Skipping to it by offset, as dump did, builds the INSERT text of every row before it: 1.4 s for the 3 integers
		// of quote() alone on the test-farm NUC, and with dump's CASE the 1.5 s non-WAL cap, so every page from there on
		// failed at the same cursor. A faster machine may finish under the cap, so 500 ms passes too.
		String inserts = "SELECT 'INSERT INTO \"big\" VALUES(' || " + dumpValue("a") + " || ',' || " + dumpValue("b") + " || ',' || "
				+ dumpValue("c") + " || ');', _rowid_ FROM \"big\"";
		Result plan = query(srv, "EXPLAIN QUERY PLAN " + inserts + " WHERE _rowid_ > ? ORDER BY _rowid_", new Object[]{5999000L}, 0,
				100, 4096, 1024, MAX, FAR);
		eq(plan.rows.get(0)[3], "SEARCH big USING INTEGER PRIMARY KEY (rowid>?)", "dump: a page seeks to its first rowid");
		long pageStart = System.currentTimeMillis();
		Result page = query(srv, inserts + " WHERE _rowid_ > ? ORDER BY _rowid_", new Object[]{5999000L}, 0, 1000, MAX, MAX, MAX,
				System.currentTimeMillis() + 8000);
		long pageMs = System.currentTimeMillis() - pageStart;
		eq(page.rows.size(), 1000, "dump: the last page by key");
		eq(page.rows.get(0)[1], 5999001L, "dump: starting after the key");
		eq(page.rows.get(0)[0], "INSERT INTO \"big\" VALUES(1,221,478);", "dump: with its INSERT");
		check(pageMs < 1000, "dump: the last page by key took " + pageMs + " ms");
		int byOffset = 0;
		long offsetStart = System.currentTimeMillis();
		try {
			query(srv, inserts + " ORDER BY _rowid_", new Object[0], 5999000, 1000, MAX, MAX, MAX, System.currentTimeMillis() + 8000);
		} catch (DebugEngineException e) {
			byOffset = e.sqliteCode;
		}
		long offsetMs = System.currentTimeMillis() - offsetStart;
		check(byOffset == 9 || offsetMs >= 500, "dump: the same page by offset reads every row before it: " + offsetMs + " ms, code "
				+ byOffset);
		Helper.exec(app, "DROP TABLE big");
		NativeBridge.close(srv);
		Helper.close(app);

		// WAL mode: no cap, the call's deadline (3.5 s here) is what stops the read, and the app is never held up
		String walPath = dir.resolve("wal.db").toString();
		long walApp = Helper.open(walPath);
		eq(Helper.exec(walApp, "PRAGMA journal_mode=WAL"), 0, "WAL on");
		eq(Helper.exec(walApp, "CREATE TABLE t(id INTEGER)"), 0, "create in WAL");
		eq(Helper.exec(walApp, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<300) INSERT INTO t SELECT x FROM c"), 0,
				"insert in WAL");
		long walSrv = NativeBridge.openServer(walPath.getBytes(StandardCharsets.UTF_8), false);
		Ran wal = new Ran();
		Thread wt = longRead(walSrv, System.currentTimeMillis() + 3500, wal);
		Thread.sleep(300);
		long w0 = System.currentTimeMillis();
		eq(Helper.exec(walApp, "INSERT INTO t(id) VALUES(5001)"), 0, "the app commits during a long read of a WAL database");
		check(System.currentTimeMillis() - w0 < 500, "the WAL commit did not wait");
		wt.join();
		eq(wal.code, 9, "the WAL read ended at its deadline: SQLITE_INTERRUPT");
		check(wal.message != null && wal.message.contains("time limit") && !wal.message.contains("WAL"), "the WAL message: " + wal.message);
		check(wal.ms >= 3000 && wal.ms < 5000, "the WAL read ran " + wal.ms + " ms, past the non-WAL cap");
		NativeBridge.close(walSrv);
		Helper.close(walApp);
	}

	/**
	 * The keys of table(k), as hex, paged one row at a time as dump pages a WITHOUT ROWID table: with bytes, k is read as its bytes when TEXT and bound back as CAST(? AS TEXT); without, as a value (a String for TEXT) bound as is. Stops at 20 pages.
	 */
	static List<String> pageByKey(long h, String table, boolean bytes) throws DebugEngineException {
		String key = bytes ? "CASE WHEN typeof(k) = 'text' THEN CAST(k AS BLOB) ELSE k END, typeof(k) = 'text'" : "k";
		String select = "SELECT hex(CAST(k AS BLOB)), " + key + " FROM \"" + table + "\"";
		String order = " ORDER BY k COLLATE \"BINARY\"";
		List<String> seen = new ArrayList<>();
		Object[] last = null;
		for (int i = 0; i < 20; i++) {
			Result page;
			if (last == null) {
				page = query(h, select + order, new Object[0], 0, 1, 4096, 4096, MAX, FAR);
			} else {
				boolean text = bytes && Long.valueOf(1).equals(last[2]);
				page = query(h, select + " WHERE k > " + (text ? "CAST(? AS TEXT)" : "?") + " COLLATE \"BINARY\"" + order,
						new Object[]{last[1]}, 0, 1, 4096, 4096, MAX, FAR);
			}
			if (page.rows.isEmpty())
				break;
			last = page.rows.get(0);
			seen.add((String) last[0]);
		}
		return seen;
	}

	/** kt's keys as hex, paged one row at a time; with codeUnits the TEXT key is bound as dump binds it from UTF-16. */
	static List<String> pageUtf16(long h, boolean be, boolean codeUnits) throws DebugEngineException {
		String select = "SELECT hex(CAST(k AS BLOB)), CAST(k AS BLOB) FROM kt";
		String order = " ORDER BY k COLLATE \"BINARY\"";
		List<String> seen = new ArrayList<>();
		byte[] last = null;
		for (int i = 0; i < 20; i++) {
			Result page;
			if (last == null) {
				page = query(h, select + order, new Object[0], 0, 1, 4096, 4096, MAX, FAR);
			} else if (codeUnits) {
				char[] units = new char[last.length / 2];
				for (int u = 0; u < units.length; u++) {
					int hi = last[2 * u + (be ? 0 : 1)] & 0xff, lo = last[2 * u + (be ? 1 : 0)] & 0xff;
					units[u] = (char) ((hi << 8) | lo);
				}
				page = query(h, select + " WHERE k > ? COLLATE \"BINARY\"" + order, new Object[]{new String(units)}, 0, 1, 4096, 4096, MAX,
						FAR);
			} else {
				page = query(h, select + " WHERE k > CAST(? AS TEXT) COLLATE \"BINARY\"" + order, new Object[]{last}, 0, 1, 4096, 4096,
						MAX, FAR);
			}
			if (page.rows.isEmpty())
				break;
			seen.add((String) page.rows.get(0)[0]);
			last = (byte[]) page.rows.get(0)[1];
		}
		return seen;
	}

	static void pausesAndLocks(Path dir) throws Exception {
		String p = dir.resolve("locks.db").toString();
		long a = Helper.open(p);
		long b = Helper.open(p);
		eq(Helper.exec(a, "CREATE TABLE t(x)"), 0, "locks: schema");
		eq(Helper.busyTimeout(b, 100), 0, "locks: b's timeout");
		NativeBridge.waitOutPauses(b, true);
		eq(NativeBridge.transaction(a), 0, "locks: none");
		eq(Helper.exec(a, "BEGIN IMMEDIATE; INSERT INTO t VALUES(1)"), 0, "locks: a writes");
		eq(NativeBridge.transaction(a), 7, "locks: a's transaction is open and writes");
		NativeBridge.pauseWithLocks(true);
		int[] rc = {-1};
		Thread writer = new Thread(() -> rc[0] = Helper.exec(b, "INSERT INTO t VALUES(2)"));
		writer.start();
		writer.join(500);
		check(writer.isAlive(), "locks: b waits past its timeout while a is paused");
		NativeBridge.abortTransaction(a);
		writer.join(10000);
		eq(rc[0], 0, "locks: and writes once a's transaction is aborted");
		check(NativeBridge.waitedOutMs(b) >= 400, "locks: b's wait for the pause is counted");
		eq(NativeBridge.waitedOutMs(a), 0L, "locks: a had none");
		NativeBridge.pauseWithLocks(false);
		eq(NativeBridge.transaction(a), 1, "locks: a still has one to end");
		eq(Helper.exec(a, "ROLLBACK"), 0, "locks: and ends it");
		eq(Helper.exec(a, "BEGIN IMMEDIATE"), 0, "locks: a begins again");
		NativeBridge.abortTransaction(a);
		NativeBridge.endAbortedTransaction(a);
		eq(NativeBridge.transaction(a), 0, "locks: an aborted one ended for the app");
		NativeBridge.waitOutPauses(b, false);
		try {
			NativeBridge.waitOutPauses(12345, true);
			check(false, "locks: an unknown connection");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 12, "locks: an unknown connection is refused, not used");
		}
		try {
			NativeBridge.abortTransaction(12345);
			check(false, "locks: abort on an unknown connection");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 12, "locks: nor aborted");
		}
		eq(NativeBridge.transaction(12345), 0, "locks: nor asked");
		eq(Helper.close(b), 0, "locks: close b");
		eq(Helper.close(a), 0, "locks: close a");
	}

	/** The last line of sql's EXPLAIN QUERY PLAN, or all of them joined when there are more. */
	static String plan(long h, String sql, Object[] args) throws DebugEngineException {
		List<String> lines = new ArrayList<>();
		for (Object[] row : query(h, "EXPLAIN QUERY PLAN " + sql, args, 0, 100, 4096, 1024, MAX, FAR).rows)
			lines.add((String) row[3]);
		return String.join("; ", lines);
	}

	static Result q(long h, String sql) throws DebugEngineException {
		return query(h, sql, new Object[0], 0, 1000, 4096, 1024, MAX, FAR);
	}

	static Result q(long h, String sql, String arg) throws DebugEngineException {
		return query(h, sql, new Object[]{arg}, 0, 1000, 4096, 1024, MAX, FAR);
	}

	@SuppressWarnings("unchecked")
	static Result query(long h, String sql, Object[] args, long offset, int maxRows, int maxText, int maxBlob, int maxTotal,
			long deadline) throws DebugEngineException {
		return named(h, sql, args, null, offset, maxRows, maxText, maxBlob, maxTotal, deadline);
	}

	static String readRows(long n) {
		return "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x<" + n + ") "
				+ "SELECT count(*) FROM c, (SELECT id FROM t LIMIT 1)";
	}

	/** "code message" of the refusal, or null when the query ran. */
	static String refusal(long h, String sql) {
		try {
			q(h, sql);
			return null;
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	/**
	 * ADFA-7304: RETURNING rows within query's limits. SQLite makes every change in the first step, so a statement stopped at a limit is reset, which commits all of it (comment 41621).
	 */
	static void returningCaps(long w, long r, long app) throws Exception {
		eq(exec(w, "CREATE TABLE rt(id INTEGER PRIMARY KEY, v INTEGER, s TEXT, b BLOB)"), 0L, "create rt");
		eq(exec(w, "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 50) "
				+ "INSERT INTO rt SELECT x, 0, printf('%.20c', 'x'), x'0102030405' FROM c"), 50L, "50 rows");

		// past the row cap: the capped rows, has_more, every change made and counted
		Object[] ret = run(w, "UPDATE rt SET v = v + 1 RETURNING *", null, 3, 4096, 1024, MAX, FAR);
		Result rows = rowsOf(ret);
		eq(rows.rows.size(), 3, "3 rows, the cap");
		check(rows.hasMore, "has_more past the cap");
		eq(counts(ret)[0], 50L, "changes counts every row written, not only those returned");
		eq(q(r, "SELECT count(*) FROM rt WHERE v = 1").rows.get(0)[0], 50L, "and every row was updated, and committed");
		eq(Arrays.asList(rows.columns), Arrays.asList("id", "v", "s", "b"), "RETURNING * columns");
		eq(Arrays.asList(rows.declaredTypes), Arrays.asList("INTEGER", "INTEGER", "TEXT", "BLOB"), "declared types, as query's");

		// the byte budget: the first row always comes back, the rest is has_more
		ret = run(w, "UPDATE rt SET v = v + 1 RETURNING s", null, 1000, 4096, 1024, 10, FAR);
		eq(rowsOf(ret).rows.size(), 1, "the budget keeps the first row only");
		check(rowsOf(ret).hasMore, "and says there is more");
		eq(counts(ret)[0], 50L, "every row still counted");
		eq(q(r, "SELECT count(*) FROM rt WHERE v = 2").rows.get(0)[0], 50L, "and updated");

		// a wide row is cut as in query
		ret = run(w, "UPDATE rt SET v = v + 1 WHERE id = 1 RETURNING s, b", null, 1000, 4, 2, MAX, FAR);
		rows = rowsOf(ret);
		eq(rows.rows.get(0)[0], "xxxx", "TEXT cut at its limit");
		eq(((byte[]) rows.rows.get(0)[1]).length, 2, "BLOB cut at its limit");
		eq(rows.cut, set(0L, 1L), "both listed as cut");

		// DELETE ... RETURNING cut short deletes every row
		ret = run(w, "DELETE FROM rt WHERE id > 40 RETURNING id", null, 2, 4096, 1024, MAX, FAR);
		eq(rowsOf(ret).rows.size(), 2, "2 rows back");
		eq(counts(ret)[0], 10L, "10 deleted");
		eq(q(r, "SELECT count(*) FROM rt WHERE id > 40").rows.get(0)[0], 0L, "all 10 gone");

		// The commit at the reset can fail: the app holds a read transaction (SHARED, rollback journal), so the
		// write waits to commit until busy_cb gives up at the 1.5 s cap. That is classified as a stalled step is
		// (SQLITE_INTERRUPT, "Try it again"), and still says that nothing was kept.
		eq(Helper.exec(app, "BEGIN; SELECT count(*) FROM rt"), 0, "the app opens a read transaction");
		long stalled = System.currentTimeMillis();
		try {
			NativeBridge.execute(w, "UPDATE rt SET v = 100 RETURNING id", new Object[0], null, 1, 4096, 1024, MAX, FAR);
			check(false, "a write whose commit failed returned rows");
		} catch (DebugEngineException e) {
			long ms = System.currentTimeMillis() - stalled;
			eq(e.sqliteCode, 9, "the failed commit stopped at the cap: SQLITE_INTERRUPT, as a stalled step is");
			check(e.getMessage().contains("rolled back") && e.getMessage().contains("Try it again"),
					"and gives the advice: " + e.getMessage());
			check(ms >= 1400 && ms < 2400, "after " + ms + " ms, near the 1500 ms cap");
		}
		eq(Helper.exec(app, "COMMIT"), 0, "the app ends its transaction");
		eq(Helper.autocommit(app), 1, "the app's connection is in autocommit");
		eq(q(r, "SELECT count(*) FROM rt WHERE v = 100").rows.get(0)[0], 0L, "and nothing of the failed write was kept");
		eq(exec(w, "UPDATE rt SET v = 7 WHERE id = 1"), 1L, "the writable connection still writes");
		eq(exec(w, "DROP TABLE rt"), 0L, "drop rt");

		// FAIL conflict resolution keeps the rows changed before the failing one, and the error counts them;
		// ABORT, the default, keeps none.
		exec(w, "CREATE TABLE fr(id INTEGER PRIMARY KEY, u UNIQUE)");
		exec(w, "INSERT INTO fr VALUES(1, 10)");
		try {
			run(w, "INSERT OR FAIL INTO fr(id, u) VALUES(2, 20), (3, 30), (4, 10) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
			check(false, "an OR FAIL write that failed returned rows");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "OR FAIL on a duplicate: SQLITE_CONSTRAINT");
			check(e.getMessage().contains("The 2 rows it changed before the failure were kept"), "the error counts what was kept: " + e.getMessage());
			check(!e.getMessage().contains("triggers"), "with no trigger or foreign key action, no warning of their rows: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM fr").rows.get(0)[0], 3L, "and those 2 rows are committed");
		try {
			run(w, "INSERT INTO fr(id, u) VALUES(5, 50), (6, 10) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
			check(false, "an ABORT write that failed returned rows");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "ABORT on a duplicate: SQLITE_CONSTRAINT");
			check(!e.getMessage().contains("kept"), "ABORT keeps nothing, and the error claims nothing was kept: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM fr").rows.get(0)[0], 3L, "and nothing of the ABORT write was kept");

		// ROLLBACK resolution fails the statement and keeps nothing (no claim of kept rows, unlike FAIL)
		try {
			run(w, "INSERT OR ROLLBACK INTO fr(id, u) VALUES(7, 70), (8, 10) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
			check(false, "an OR ROLLBACK write that failed returned rows");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "OR ROLLBACK on a duplicate: SQLITE_CONSTRAINT");
			check(!e.getMessage().contains("kept"), "OR ROLLBACK keeps nothing, and the error claims nothing was kept: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM fr").rows.get(0)[0], 3L, "and nothing of the OR ROLLBACK write was kept");
		eq(Helper.autocommit(app), 1, "the app's connection is in autocommit");
		eq(exec(w, "UPDATE fr SET u = u WHERE id = 1"), 1L, "the writable connection still writes");

		// IGNORE skips the duplicate: the other rows come back and are counted
		Object[] ign = run(w, "INSERT OR IGNORE INTO fr(id, u) VALUES(9, 90), (10, 10), (11, 110) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
		eq(rowsOf(ign).rows.size(), 2, "OR IGNORE returns the 2 rows it inserted");
		eq(rowsOf(ign).rows.get(0)[0], 9L, "the first");
		eq(rowsOf(ign).rows.get(1)[0], 11L, "and the last, the duplicate skipped");
		eq(counts(ign)[0], 2L, "changes counts the 2 inserted");
		eq(q(r, "SELECT count(*) FROM fr").rows.get(0)[0], 5L, "and the table has them");

		// REPLACE deletes the conflicting row and inserts the new one
		Object[] rep = run(w, "INSERT OR REPLACE INTO fr(id, u) VALUES(12, 10) RETURNING id", null, 1000, 4096, 1024, MAX, FAR);
		eq(rowsOf(rep).rows.size(), 1, "OR REPLACE returns its row");
		eq(rowsOf(rep).rows.get(0)[0], 12L, "the new row");
		eq(counts(rep)[0], 1L, "changes counts the insert, not the replaced row");
		eq(q(r, "SELECT count(*) FROM fr WHERE id = 1").rows.get(0)[0], 0L, "the conflicting row is gone");
		eq(q(r, "SELECT count(*) FROM fr").rows.get(0)[0], 5L, "one in, one out");
		eq(exec(w, "DROP TABLE fr"), 0L, "drop fr");

		// Triggers move the total change count even when ABORT rolls their rows back, and a trigger's RAISE(FAIL)
		// keeps what the trigger wrote with the statement's own count at 0: only that count proves FAIL kept rows.
		// The audit table is read on r, a separate connection, so it sees only what was committed.
		String seed = "INSERT INTO ta VALUES(1, 1), (2, 2), (3, 3), (4, 40)";
		String clash = " ta SET v = CASE id WHEN 4 THEN 103 ELSE v + 100 END";
		exec(w, "CREATE TABLE ta(id INTEGER PRIMARY KEY, v UNIQUE)");
		exec(w, "CREATE TABLE audit(x)");
		exec(w, seed);
		exec(w, "CREATE TRIGGER ta_after AFTER UPDATE ON ta BEGIN INSERT INTO audit VALUES(old.id); END");
		try {
			run(w, "UPDATE" + clash, null, 1000, 4096, 1024, MAX, FAR);
			check(false, "an ABORT write with an audit trigger that failed returned");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "ABORT with an audit trigger: SQLITE_CONSTRAINT");
			check(!e.getMessage().contains("FAIL conflict resolution"), "ABORT is not reported as FAIL: " + e.getMessage());
			check(e.getMessage().contains("Rows written by triggers or foreign key actions may have been kept: check the data before retrying"),
					"the moved total is reported as unknown trigger rows: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM audit").rows.get(0)[0], 0L, "ABORT kept none of the trigger's rows");
		eq(q(r, "SELECT count(*) FROM ta WHERE v > 100").rows.get(0)[0], 0L, "nor any update");
		try {
			run(w, "UPDATE OR FAIL" + clash, null, 1000, 4096, 1024, MAX, FAR);
			check(false, "an OR FAIL write with an audit trigger that failed returned");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "OR FAIL with an audit trigger: SQLITE_CONSTRAINT");
			check(e.getMessage().contains("The 3 rows it changed before the failure were kept")
					&& e.getMessage().contains("rows written by triggers or foreign key actions may also have been kept"),
					"OR FAIL counts its own rows, not the trigger's, and warns of those: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM audit").rows.get(0)[0], 3L, "OR FAIL kept the trigger's 3 rows");
		eq(exec(w, "DROP TRIGGER ta_after"), 0L, "drop the AFTER trigger");
		exec(w, "DELETE FROM audit");
		exec(w, "DELETE FROM ta");
		exec(w, seed);
		exec(w, "CREATE TRIGGER ta_before BEFORE UPDATE ON ta BEGIN INSERT INTO audit VALUES(old.id); SELECT RAISE(FAIL, 'no'); END");
		try {
			run(w, "UPDATE ta SET v = v + 100", null, 1000, 4096, 1024, MAX, FAR);
			check(false, "a write stopped by RAISE(FAIL) returned");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 19, "RAISE(FAIL): SQLITE_CONSTRAINT");
			check(!e.getMessage().contains("The 0 rows"), "RAISE(FAIL) before any row changed claims no count: " + e.getMessage());
			check(e.getMessage().contains("Rows written by triggers or foreign key actions may have been kept: check the data before retrying"),
					"and warns of the trigger's rows: " + e.getMessage());
		}
		eq(q(r, "SELECT count(*) FROM audit").rows.get(0)[0], 1L, "RAISE(FAIL) kept the row its trigger wrote");
		eq(q(r, "SELECT count(*) FROM ta WHERE v > 100").rows.get(0)[0], 0L, "but no update");
		eq(exec(w, "DROP TABLE ta"), 0L, "drop ta");
		eq(exec(w, "DROP TABLE audit"), 0L, "drop audit");

		// The time limit after rows came back: the first step (every change) must finish within 1.5 s, and
		// copying every row out must run past it, and SQLite rolls back the whole statement (41621). The table
		// is filled on the app's connection, which has no time limit, and sized to this machine by bisection
		// between lo, the largest size whose copy finished within the limit, and hi, the smallest size whose
		// first step was too slow: halved while the limit cuts the first step (run with a statement that stops
		// after one row), doubled while copying every row out finishes within the limit, and the middle once both
		// bounds are known. A first step that finishes, however slowly, goes on to the traced attempt. Each try
		// that finishes commits, so every try writes a value of its own and the final check counts only that
		// value. The limit must strike while rows are being copied: a trace on the server connection
		// (Helper.traceRows) counts the rows SQLite handed out, and 0 means the first step was cut instead (too
		// slow: that size is a new hi). If no size fits, the test fails rather than pass without reaching the path.
		eq(Helper.exec(app, "CREATE TABLE big(id INTEGER PRIMARY KEY, v, a, b, c, d, e, f, g, h)"), 0, "the app creates big");
		long bigRows = 0;
		long target = 400000;
		long value = 0;
		long firstStep = -1;
		long fastCopy = -1;
		long lo = 0;
		long hi = Long.MAX_VALUE;
		boolean reached = false;
		StringBuilder sizes = new StringBuilder();
		for (int tries = 0; tries < 12 && !reached; tries++) {
			if (target > bigRows) {
				eq(Helper.exec(app, "WITH RECURSIVE c(x) AS (SELECT " + (bigRows + 1) + " UNION ALL SELECT x + 1 FROM c WHERE x < " + target + ") "
						+ "INSERT INTO big SELECT x, 0, 'aaaa', 'bbbb', 'cccc', 'dddd', 'eeee', 'ffff', 'gggg', 'hhhh' FROM c"), 0,
						"the app fills big to " + target + " rows");
			} else if (target < bigRows) {
				eq(Helper.exec(app, "DELETE FROM big WHERE id > " + target), 0, "the app shrinks big to " + target + " rows");
			}
			bigRows = target;
			long t = System.currentTimeMillis();
			try {
				eq(counts(run(w, "UPDATE big SET v = " + (++value) + " RETURNING *", null, 1, 4096, 1024, MAX, FAR))[0], bigRows, "one row back: every row changed");
				firstStep = System.currentTimeMillis() - t;
			} catch (DebugEngineException e) {
				// the first step alone passed the limit (a busy machine): too slow, so halve the table
				eq(e.sqliteCode, 9, "only the time limit stops the first step: SQLITE_INTERRUPT");
				firstStep = Long.MAX_VALUE;
			}
			sizes.append(bigRows).append(" rows: first step ").append(firstStep == Long.MAX_VALUE ? "cut" : firstStep + " ms");
			if (firstStep == Long.MAX_VALUE) {
				hi = bigRows;
				if (bigRows < 25000)
					break;
				target = lo > 0 ? (lo + hi) / 2 : bigRows / 2;
				if (target <= lo)
					break; // lo and hi are next to each other: no size between them
				sizes.append("; ");
				continue;
			}
			long copyValue = ++value;
			t = System.currentTimeMillis();
			Helper.traceRows(w, true);
			try {
				run(w, "UPDATE big SET v = " + copyValue + " RETURNING *", null, 1 << 30, 4096, 1024, 1 << 30, FAR);
				// copying finished within the limit (a fast machine): grow the table, up to a size that was
				// already too slow for the first step
				fastCopy = System.currentTimeMillis() - t;
				sizes.append(", copy ").append(fastCopy).append(" ms; ");
				lo = bigRows;
				if (bigRows >= 3200000)
					break;
				target = hi == Long.MAX_VALUE ? bigRows * 2 : (lo + hi) / 2;
				if (target <= lo)
					break;
			} catch (DebugEngineException e) {
				eq(e.sqliteCode, 9, "stopped while its rows came back: SQLITE_INTERRUPT");
				check(e.getMessage().contains("rolled back"), "the message says it was rolled back: " + e.getMessage());
				eq(q(r, "SELECT count(*) FROM big WHERE v = " + copyValue).rows.get(0)[0], 0L, "and nothing was kept, though rows had come back");
				long copied = Helper.tracedRows();
				if (copied > 0) {
					check(copied < bigRows, "the limit struck before every row came back: " + copied + " of " + bigRows);
					reached = true;
				} else {
					// no row came back: the first step was cut, so this size is too slow for it
					sizes.append(", cut in its first step; ");
					hi = bigRows;
					if (bigRows < 25000)
						break;
					target = lo > 0 ? (lo + hi) / 2 : bigRows / 2;
					if (target <= lo)
						break;
				}
			}
		}
		check(reached, "the time limit struck while rows came back: tried " + sizes + " (lo " + lo + ", hi " + (hi == Long.MAX_VALUE ? "none" : hi)
				+ "); copying every row out last finished in " + fastCopy + " ms");
		System.out.println("RETURNING time limit: " + bigRows + " rows, first step " + firstStep + " ms");
		eq(Helper.exec(app, "DROP TABLE big"), 0, "the app drops big");
	}

	/** The row events (kind 4) in the buffer, read from the start; the records' layout is in sqlitedbg.h. */
	static long rowEvents() {
		byte[] buf = new byte[1 << 20];
		long[] out = new long[4];
		NativeBridge.readEvents(0, buf, out);
		java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
		long rows = 0;
		for (int at = 0; at < out[2]; at += b.getInt(at)) {
			if (b.getInt(at + 4) == 4)
				rows++;
		}
		return rows;
	}

	/** The rowid execute reports, or null (Long.MIN_VALUE on the wire) when the statement inserted no row. */
	static Long rowid(long h, String sql, Object... args) throws DebugEngineException {
		long r = counts(run(h, sql, null, 1000, 4096, 1024, MAX, FAR, args))[1];
		return r == Long.MIN_VALUE ? null : r;
	}

	/** How many rows insertRows writes in about targetMs on this machine, timed on the writable connection w. */
	static long rowsFor(long w, String table, long targetMs) throws DebugEngineException {
		for (long n = 20000;; n *= 4) {
			long t = System.nanoTime();
			exec(w, insertRows(table, n));
			long ms = (System.nanoTime() - t) / 1_000_000;
			exec(w, "DELETE FROM " + table);
			if (ms >= 40)
				return Math.max(n, n * targetMs / ms);
		}
	}

	/** What execute returned as rows, unpacked as query's are. */
	@SuppressWarnings("unchecked")
	static Result rowsOf(Object[] r) {
		Result out = new Result();
		out.columns = (String[]) r[0];
		out.rows = (List<Object[]>) r[1];
		long[] c = (long[]) r[2];
		out.truncated = c[0];
		out.hasMore = c[1] != 0;
		for (int i = 2; i < c.length; i++)
			out.cut.add(c[i]);
		out.declaredTypes = (String[]) r[3];
		return out;
	}

	/** execute with query's limits and no names: [columns, rows, counts, decltypes, {changes, last_insert_rowid}]. */
	static Object[] run(long h, String sql, byte[][] names, int maxRows, int maxText, int maxBlob, int maxTotal, long deadline,
			Object... args) throws DebugEngineException {
		Object[] r = NativeBridge.execute(h, sql, args, names, maxRows, maxText, maxBlob, maxTotal, deadline);
		eq(r.length, 5, "execute returns the rows, then {changes, last_insert_rowid}");
		return r;
	}

	static Set<Long> set(Long... v) {
		return new HashSet<>(Arrays.asList(v));
	}

	static String show(Object o) {
		return o instanceof byte[] ? Arrays.toString((byte[]) o) : String.valueOf(o);
	}

	static void tableAccess(Path dir) throws Exception {
		String p = dir.resolve("access.db").toString();
		long a = Helper.open(p);
		eq(Helper.exec(a, "CREATE TABLE foo(a, b); CREATE TABLE bar(c, d); CREATE TABLE log(m); CREATE TABLE \"h\u00e9 t\"(x);"
				+ "CREATE VIEW v AS SELECT a FROM foo; CREATE TRIGGER tr AFTER DELETE ON bar BEGIN INSERT INTO log VALUES(old.c); END;"
				+ "INSERT INTO foo VALUES(1, 2)"), 0, "access: schema");
		eq(access(a, "SELECT a, b FROM foo WHERE a = ?"), Arrays.asList("read foo"), "access: one entry, not one a column");
		eq(access(a, "SELECT count(*) FROM foo"), Arrays.asList("read foo"), "access: no column named");
		eq(access(a, "INSERT INTO bar SELECT a, b FROM foo"), Arrays.asList("insert bar", "read foo"), "access: a SELECT in an INSERT");
		eq(access(a, "SELECT 1 WHERE EXISTS (SELECT 1 FROM foo WHERE a IN (SELECT c FROM bar))"), Arrays.asList("read bar", "read foo"),
				"access: nested SELECTs");
		eq(access(a, "WITH w AS (SELECT c FROM bar) SELECT * FROM w"), Arrays.asList("read bar in w"), "access: a WITH name is not a table, but says where");
		eq(access(a, "UPDATE foo SET a = 1 WHERE b = 2"), Arrays.asList("read foo", "update foo"), "access: UPDATE");
		eq(access(a, "INSERT INTO foo VALUES(1, 2)"), Arrays.asList("insert foo"), "access: INSERT");
		eq(access(a, "REPLACE INTO foo VALUES(1, 2)"), Arrays.asList("insert foo"), "access: REPLACE");
		eq(access(a, "DELETE FROM foo"), Arrays.asList("delete foo"), "access: DELETE");
		check(access(a, "DELETE FROM bar").contains("insert log in tr"), "access: through a trigger");
		check(access(a, "SELECT a FROM v").contains("read foo in v"), "access: through a view");
		eq(access(a, "SELECT x FROM \"h\u00e9 t\""), Arrays.asList("read h\u00e9 t"), "access: a name that is not ASCII");
		eq(access(a, "CREATE TABLE new1(z)"), Arrays.asList("create new1"), "access: CREATE TABLE, without SQLite's own tables");
		eq(access(a, "ALTER TABLE foo ADD COLUMN z"), Arrays.asList("alter foo"), "access: ALTER TABLE");
		eq(columns(a, "SELECT a, a FROM foo WHERE b = ?"), Arrays.asList("read foo.a", "read foo.b"), "access: each column once");
		eq(columns(a, "SELECT * FROM foo"), Arrays.asList("read foo.a", "read foo.b"), "access: SELECT * reads each column");
		eq(columns(a, "SELECT count(*) FROM foo"), Arrays.asList("read foo"), "access: count(*) reads no column");
		eq(columns(a, "UPDATE foo SET a = a + 1 WHERE b = 1"), Arrays.asList("read foo.a", "read foo.b", "update foo.a"), "access: UPDATE's columns");
		eq(columns(a, "INSERT INTO foo(a) VALUES(1)"), Arrays.asList("insert foo"), "access: INSERT names no column");
		eq(columns(a, "DELETE FROM foo WHERE b = 1"), Arrays.asList("delete foo", "read foo.b"), "access: DELETE's WHERE");
		eq(columns(a, "SELECT oid FROM foo"), Arrays.asList("read foo", "read foo.ROWID"), "access: a rowid that is not a column");
		eq(columns(a, "WITH w AS (SELECT c, d FROM bar) SELECT c FROM w"), Arrays.asList("read bar.c in w", "read bar.d in w"),
				"access: a WITH reads all it lists");
		eq(Helper.exec(a, "CREATE TABLE k(id INTEGER PRIMARY KEY, n UNIQUE); CREATE VIEW w2 AS SELECT id, n FROM k"), 0, "access: more schema");
		eq(columns(a, "SELECT rowid FROM k"), Arrays.asList("read k", "read k.id"), "access: a rowid that is a column goes by its name");
		eq(columns(a, "INSERT INTO k VALUES(1, 2) ON CONFLICT(id) DO UPDATE SET n = excluded.n"),
				Arrays.asList("insert k", "read k.id", "update k.n"), "access: an upsert's update");
		check(columns(a, "SELECT id FROM w2").containsAll(Arrays.asList("read k.id in w2", "read k.n in w2", "read w2.id")),
				"access: a view reads all it lists");
		eq(columnNames(p, "k"), "id n", "access: TableConditionCheck reads a table's columns");
		eq(columnNames(p, "w2"), "id n", "access: and a view's");
		check(columns(a, "UPDATE k SET rowid = 5").contains("update k.ROWID"), "access: setting a rowid goes by ROWID always");
		check(columns(a, "DELETE FROM bar").contains("read bar.c in tr"), "access: a trigger's old.c is a read");
		eq(Helper.exec(a, "DROP VIEW w2; DROP TABLE k"), 0, "access: drop them");
		eq(access(a, "DROP TABLE log"), Arrays.asList("drop log"), "access: DROP TABLE, not a delete too");
		eq(access(a, "CREATE INDEX i ON foo(a)"), Arrays.asList("read foo"), "access: CREATE INDEX reads its table");
		eq(access(a, "DELETE FROM foo"), Arrays.asList("delete foo"), "access: DELETE after a DROP TABLE");
		for (String none : new String[]{"SELECT 1", "", "COMMIT;", "BEGIN IMMEDIATE;", "SELECT nope(", "SELECT a FROM missing"})
			eq(access(a, none), new ArrayList<String>(), "access: none for " + none);

		eq(Helper.exec(a, "SELECT a FROM new1"), 1, "access: nothing ran, so the table was not created");
		eq(access(a, "PRAGMA recursive_triggers = ON"), new ArrayList<String>(), "access: a PRAGMA has none");
		NativeBridge.setClientConnected(true);
		NativeBridge.setRowCapture(1, 0, 0);
		long rows = rowEvents();
		eq(Helper.exec(a, "SELECT 1 FROM pragma_recursive_triggers WHERE recursive_triggers = 1"), 0, "access: read the setting");
		eq(rowEvents(), rows, "access: and the PRAGMA was not applied");
		eq(Helper.exec(a, "PRAGMA recursive_triggers = ON"), 0, "access: the app's own PRAGMA still runs");
		eq(Helper.exec(a, "SELECT 1 FROM pragma_recursive_triggers WHERE recursive_triggers = 1"), 0, "access: read the setting again");
		eq(rowEvents(), rows + 1, "access: and it is applied");
		NativeBridge.setRowCapture(0, 0, 0);
		NativeBridge.setClientConnected(false);

		eq(Helper.exec(a, "BEGIN; INSERT INTO foo VALUES(3, 4)"), 0, "access: in a transaction");
		eq(access(a, "SELECT a FROM foo"), Arrays.asList("read foo"), "access: inside the app's transaction");
		eq(Helper.autocommit(a), 0, "access: which stays open");
		eq(Helper.exec(a, "COMMIT"), 0, "access: and commits");
		try {
			NativeBridge.tableAccess(12345, "SELECT 1");
			check(false, "access: an unknown connection");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 12, "access: an unknown connection is refused, not used");
		}
		eq(Helper.close(a), 0, "access: close, so no statement was left open");
	}

	/** The savepoint around one statement, as resume, undo_statement and fail_statement end it (ADFA-7872). */
	static void undo(Path dir) throws Exception {
		long a = Helper.open(dir.resolve("undo.db").toString());
		eq(Helper.exec(a, "PRAGMA foreign_keys = 1; CREATE TABLE p(id INTEGER PRIMARY KEY);"
				+ "CREATE TABLE c(p REFERENCES p DEFERRABLE INITIALLY DEFERRED)"), 0, "undo: schema");
		byte[] insert = "INSERT INTO c VALUES(1)".getBytes(StandardCharsets.UTF_8);
		check(NativeBridge.beginUndo(a, insert), "undo: an INSERT");
		eq(Helper.exec(a, "INSERT INTO c VALUES(1)"), 0, "undo: run it");
		NativeBridge.endUndo(a, true);
		eq(NativeBridge.transaction(a), 0, "undo: undone");
		check(NativeBridge.beginUndo(a, insert), "undo: again");
		eq(Helper.exec(a, "INSERT INTO c VALUES(1)"), 0, "undo: run it again");
		try {
			NativeBridge.endUndo(a, false);
			check(false, "undo: a row without its parent is not saved");
		} catch (DebugEngineException e) {
			eq(e.sqliteCode, 787, "undo: the error of the save");
			eq(e.getMessage(), "FOREIGN KEY constraint failed", "undo: its text");
		}
		check(!NativeBridge.beginUndo(a, "SELECT 1".getBytes(StandardCharsets.UTF_8)), "undo: not a SELECT");
		check(!NativeBridge.running(a), "undo: nothing runs");
		eq(Helper.close(a), 0, "undo: close");
	}

	/**
	 * #2332 review: what execute says of a write when building its result fails as a JNI allocation would. The test build's seam (SQLITEDBG_TEST) fails it on a column named sqlitedbg_test_oom_names, _row or _result.
	 */
	static void unfinishedWrites(Path dir) throws Exception {
		String p = dir.resolve("unfinished.db").toString();
		byte[] bytes = p.getBytes(StandardCharsets.UTF_8);
		long a = Helper.open(p);
		eq(Helper.exec(a, "CREATE TABLE u(id INTEGER PRIMARY KEY)"), 0, "unfinished: create");
		long w = NativeBridge.openServer(bytes, true);
		long r = NativeBridge.openServer(bytes, false);

		// at a row: finalize commits the write, and the error says so
		eq(execRefusal(w, "INSERT INTO u(id) VALUES(1), (2) RETURNING id, 0 AS sqlitedbg_test_oom_row"), COMMITTED,
				"unfinished: failing at a row, the write was committed");
		eq(q(r, "SELECT count(*) FROM u").rows.get(0)[0], 2L, "unfinished: and both rows are there");
		// after the last step
		eq(execRefusal(w, "INSERT INTO u(id) VALUES(3) RETURNING 0 AS sqlitedbg_test_oom_result"), COMMITTED,
				"unfinished: failing after the last step, the write was committed");
		eq(q(r, "SELECT count(*) FROM u").rows.get(0)[0], 3L, "unfinished: and its row is there");
		// before the first step the statement had not run: no claim about a write
		eq(execRefusal(w, "INSERT INTO u(id) VALUES(4) RETURNING 0 AS sqlitedbg_test_oom_names"), "7 out of memory",
				"unfinished: failing before the first step, nothing is claimed");
		eq(q(r, "SELECT count(*) FROM u WHERE id = 4").rows.get(0)[0], 0L, "unfinished: and nothing was written");
		// the statement failed, then its result could not be built: the statement's error is the outcome
		String failed = execRefusal(w, "INSERT INTO u(id) VALUES(3) RETURNING 0 AS sqlitedbg_test_oom_result");
		check(failed != null && failed.startsWith("19 ") && failed.contains("UNIQUE constraint failed") && !failed.contains("memory"),
				"unfinished: a failed statement reports its own error: " + failed);

		// the commit at finalize fails: an app reader holds SHARED past the 1.5 s cap
		eq(Helper.exec(a, "BEGIN"), 0, "unfinished: the app opens a read");
		eq(Helper.exec(a, "SELECT count(*) FROM u"), 0, "unfinished: and holds SHARED");
		String locked = execRefusal(w, "INSERT INTO u(id) VALUES(5) RETURNING id, 0 AS sqlitedbg_test_oom_row");
		eq(Helper.exec(a, "COMMIT"), 0, "unfinished: the app ends its read");
		check(locked != null && locked.startsWith("7 ") && locked.contains("nothing it changed was kept")
				&& locked.contains("database is locked"), "unfinished: a commit failed for a lock says nothing was kept: " + locked);
		eq(Helper.autocommit(w), 1, "unfinished: no transaction is left open");
		eq(q(r, "SELECT count(*) FROM u WHERE id = 5").rows.get(0)[0], 0L, "unfinished: SQLite rolled that write back");
		eq(exec(w, "INSERT INTO u(id) VALUES(6)"), 1L, "unfinished: the next execute writes");
		NativeBridge.close(r);
		NativeBridge.close(w);
		eq(Helper.close(a), 0, "unfinished: close the app connection");
	}

	/**
	 * dump from a UTF-16 database (ADFA-7301): a TEXT key's bytes (CAST AS BLOB, in the database's encoding) are bound back as a String of their code units. A bound BLOB under CAST(? AS TEXT), as from UTF-8, is read as UTF-8 whatever the encoding, so it started the next page elsewhere: paging one row at a time looped, or repeated and skipped rows.
	 */
	static void utf16Keys(Path dir) throws Exception {
		for (String encoding : new String[]{"UTF-16le", "UTF-16be"}) {
			boolean be = encoding.endsWith("be");
			String p = dir.resolve(encoding + ".db").toString();
			long app = Helper.open(p);
			eq(Helper.exec(app, "PRAGMA encoding = '" + encoding + "'"), 0, encoding);
			eq(Helper.exec(app, "CREATE TABLE kt(k TEXT PRIMARY KEY) WITHOUT ROWID"), 0, encoding + ": a TEXT key");
			// a lone surrogate is written as its bytes in the database's encoding
			String lone = be ? "X'D800'" : "X'00D8'";
			eq(Helper.exec(app, "INSERT INTO kt VALUES('a'), ('z'), ('\u00e9'), ('\u4e2d'), (CAST(" + (be ? "X'D83DDE00'" : "X'3DD800DE'") + " AS TEXT)), ('\uffef'), (CAST(" + lone
					+ " AS TEXT)), (CAST(" + lone + " || X'" + (be ? "0061" : "6100") + "' AS TEXT))"), 0, encoding + ": keys");
			long srv = NativeBridge.openServer(p.getBytes(StandardCharsets.UTF_8), false);
			eq(q(srv, "PRAGMA encoding").rows.get(0)[0], encoding, encoding + ": as the server reads it");
			List<String> all = new ArrayList<>();
			for (Object[] row : q(srv, "SELECT hex(CAST(k AS BLOB)) FROM kt ORDER BY k").rows)
				all.add((String) row[0]);
			eq(all.size(), 8, encoding + ": every key");
			eq(pageUtf16(srv, be, true), all, encoding + ": paged by its code units, every row once");
			check(!pageUtf16(srv, be, false).equals(all), encoding + ": as a BLOB under CAST(? AS TEXT), not");
			NativeBridge.close(srv);
			Helper.close(app);
		}
	}

	/**
	 * #2332 review: a statement with no result columns is not capped at max_rows. PRAGMA incremental_vacuum returns one empty row per page it frees, and a reset at the cap would stop it part way.
	 */
	static void vacuumRows(Path dir) throws Exception {
		String p = dir.resolve("vacuum.db").toString();
		long a = Helper.open(p);
		eq(Helper.exec(a, "PRAGMA auto_vacuum = INCREMENTAL; CREATE TABLE v(b BLOB); "
				+ "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 20) INSERT INTO v SELECT randomblob(3000) FROM c; "
				+ "DELETE FROM v"), 0, "vacuum: a database with free pages");
		long w = NativeBridge.openServer(p.getBytes(StandardCharsets.UTF_8), true);
		long r = NativeBridge.openServer(p.getBytes(StandardCharsets.UTF_8), false);
		long free = (Long) q(r, "PRAGMA freelist_count").rows.get(0)[0];
		check(free >= 8, "vacuum: " + free + " free pages, more than the row cap");
		Object[] ret = run(w, "PRAGMA incremental_vacuum", null, 2, 4096, 1024, MAX, FAR);
		eq(rowsOf(ret).rows.size(), 0, "vacuum: no rows back");
		check(!rowsOf(ret).hasMore, "vacuum: and no has_more");
		eq(q(r, "PRAGMA freelist_count").rows.get(0)[0], 0L, "vacuum: every free page freed, past the row cap of 2");
		NativeBridge.close(r);
		NativeBridge.close(w);
		Helper.close(a);
	}

	/** The outcome of a long server read run on its own thread. */
	static class Ran {
		volatile String message;
		volatile int code;
		volatile long ms;
		volatile long changes = -1;
	}

	/** What NativeBridge.query returns, unpacked. */
	static class Result {
		String[] columns;
		List<Object[]> rows;
		long truncated;
		boolean hasMore;
		Set<Long> cut = new HashSet<>();
		String[] declaredTypes;
	}
}
