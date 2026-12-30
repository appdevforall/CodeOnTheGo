import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.appdevforall.sqlitedebugger.engine.DebugEngineException;
import org.appdevforall.sqlitedebugger.engine.NativeBridge;

/**
 * NativeBridge.parseTree (ADFA-7867) and parameterColumns (ADFA-7872). With the argument "none", against a SQLite without them; else against ../sqlite-android's.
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

	/** The error of sql's tree, as "code message", or "none". */
	static String error(long h, String sql, int max) {
		try {
			NativeBridge.parseTree(h, sql, max);
			return "none";
		} catch (DebugEngineException e) {
			return e.sqliteCode + " " + e.getMessage();
		}
	}

	static void holds(long h, String sql, String... words) throws DebugEngineException {
		String tree = NativeBridge.parseTree(h, sql, 65536);
		for (String w : words)
			check(tree != null && tree.contains(w), "no " + w + " in the tree of " + sql + ": " + tree);
	}
}
