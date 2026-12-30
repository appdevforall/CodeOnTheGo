package io.requery.android.sqlite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteFullException;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.requery.android.database.sqlite.SQLiteDatabase;
import io.requery.android.database.sqlite.SQLiteStatement;
import io.requery.android.database.sqlite.SQLiteStatementHook;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The hook a debugger pauses statements with (ADFA-7872). It needs libsqlite3x.so, so it runs only as an instrumented test.
 */
@RunWith(AndroidJUnit4.class)
public class StatementHookTest {
	private final Context context = ApplicationProvider.getApplicationContext();
	private final File file = context.getDatabasePath("statement-hook.db");
	private final List<String> seen = Collections.synchronizedList(new ArrayList<>());
	private SQLiteDatabase db;

	@Test
	public void aCursorThatReadsSeveralWindowsIsSeenOnce() {
		db.execSQL("WITH RECURSIVE s(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < 3999)"
				+ " INSERT INTO t SELECT n, zeroblob(1024) FROM s");
		record();
		int rows = 0;
		try (Cursor c = db.rawQuery("SELECT n, b FROM t", null)) {
			while (c.moveToNext()) {
				rows++;
			}
		}
		assertEquals(4000, rows);
		assertEquals(Collections.singletonList("SELECT n, b FROM t"), seen);
	}

	@Test
	public void anExceptionAfterABeginOrCommitLeavesNoTransactionOpen() {
		failAfter("BEGIN EXCLUSIVE;");
		assertThrows(IllegalStateException.class, () -> db.beginTransaction());
		SQLiteStatementHook.install(null);
		assertFalse(db.inTransaction());

		db.beginTransaction();
		db.execSQL("INSERT INTO t (n) VALUES (1)");
		db.setTransactionSuccessful();
		failAfter("COMMIT;");
		assertThrows(IllegalStateException.class, () -> db.endTransaction());
		SQLiteStatementHook.install(null);
		// It was committed all the same
		assertEquals(1, count());
		db.beginTransaction();
		db.endTransaction();
	}

	@Test
	public void anExceptionAfterAStatementReachesTheAppAndUndoesNothing() {
		db.beginTransaction();
		failAfter("INSERT INTO t (n) VALUES (1)");
		assertThrows(IllegalStateException.class, () -> db.execSQL("INSERT INTO t (n) VALUES (1)"));
		SQLiteStatementHook.install(null);
		assertEquals(1, count());
		db.setTransactionSuccessful();
		db.endTransaction();
		assertEquals(1, count());
	}

	@Test
	public void anExceptionAfterAStatementThatRollsBackEndsTheTransaction() {
		db.beginTransaction();
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public void afterStatement(String databasePath, String sql, long sqlite3, int resultKind, long result, Throwable thrown) {
				throw new SQLiteFullException("full");
			}

			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				return bindArgs;
			}

			@Override
			public boolean rollsBackTransaction(Throwable thrown) {
				return thrown instanceof SQLiteFullException;
			}
		});
		assertThrows(SQLiteFullException.class, () -> db.execSQL("INSERT INTO t (n) VALUES (1)"));
		SQLiteStatementHook.install(null);
		assertEquals(0, count());
		assertThrows(SQLiteException.class, () -> db.endTransaction());
	}

	@Test
	public void anExceptionInPlaceOfACommitOrRollbackEndsTheTransactionWithoutSavingIt() throws Exception {
		for (boolean commit : new boolean[]{true, false}) {
			db.beginTransaction();
			db.execSQL("INSERT INTO t (n) VALUES (1)");
			SQLiteStatementHook.install(new SQLiteStatementHook() {
				@Override
				public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
					throw new IllegalStateException(sql);
				}
			});
			if (commit) {
				db.setTransactionSuccessful();
			}
			Exception e = assertThrows(IllegalStateException.class, () -> db.endTransaction());
			assertEquals(commit ? "COMMIT;" : "ROLLBACK;", e.getMessage());
			assertEquals(0, e.getSuppressed().length);
			SQLiteStatementHook.install(null);
			assertFalse(db.inTransaction());
			try (SQLiteStatement s = db.compileStatement("SELECT count(*) FROM t")) {
				assertEquals(0, s.simpleQueryForLong());
			}
			// Fails with "cannot start a transaction within a transaction" if SQLite's was left open
			db.beginTransaction();
			db.endTransaction();
		}
	}

	@Test
	public void anExceptionReachesTheAppInPlaceOfTheStatementAndTheConnectionIsFreed() throws Exception {
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				throw new IllegalStateException("refused");
			}
		});
		assertThrows(IllegalStateException.class, () -> db.execSQL("INSERT INTO t (n) VALUES (1)"));
		SQLiteStatementHook.install(null);
		// Another thread: this one would reuse a connection it had failed to give back
		AtomicLong rows = new AtomicLong(-1);
		Thread other = new Thread(() -> {
			try (SQLiteStatement s = db.compileStatement("SELECT count(*) FROM t")) {
				rows.set(s.simpleQueryForLong());
			}
		});
		other.start();
		other.join(10000);
		assertEquals(0, rows.get());
	}

	@Test
	public void anExceptionThatRollsBackLeavesTheAppOutsideItsTransactionAsSqliteDoes() {
		db.beginTransaction();
		db.execSQL("INSERT INTO t (n) VALUES (1)");
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				throw new SQLiteFullException("full");
			}

			@Override
			public boolean rollsBackTransaction(Throwable thrown) {
				return thrown instanceof SQLiteFullException;
			}
		});
		assertThrows(SQLiteFullException.class, () -> db.execSQL("INSERT INTO t (n) VALUES (2)"));
		SQLiteStatementHook.install(null);
		// Saved on its own, as no transaction is open any more
		db.execSQL("INSERT INTO t (n) VALUES (3)");
		db.setTransactionSuccessful();
		SQLiteException e = assertThrows(SQLiteException.class, () -> db.endTransaction());
		assertTrue(e.getMessage(), e.getMessage().contains("no transaction is active"));
		try (Cursor c = db.rawQuery("SELECT n FROM t", null)) {
			assertEquals(1, c.getCount());
			c.moveToFirst();
			assertEquals(3, c.getInt(0));
		}
		db.beginTransaction();
		db.endTransaction();
	}

	@Test
	public void anotherWriterWaitsForAPausedStatementAndThenSucceeds() throws Exception {
		CountDownLatch paused = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				if (sql.contains("VALUES (1)")) {
					paused.countDown();
					try {
						resume.await();
					} catch (InterruptedException e) {
						throw new AssertionError(e);
					}
				}
				return bindArgs;
			}
		});
		Thread first = new Thread(() -> db.execSQL("INSERT INTO t (n) VALUES (1)"));
		Thread second = new Thread(() -> db.execSQL("INSERT INTO t (n) VALUES (2)"));
		first.start();
		assertTrue(paused.await(10, TimeUnit.SECONDS));
		second.start();
		// Longer than requery's busy timeout of 2.5 s: the wait is for the connection, not in SQLite
		second.join(4000);
		assertTrue(second.isAlive());
		resume.countDown();
		first.join(10000);
		second.join(10000);
		try (Cursor c = db.rawQuery("SELECT n FROM t ORDER BY rowid", null)) {
			assertEquals(2, c.getCount());
			c.moveToFirst();
			assertEquals(1, c.getInt(0));
		}
	}

	@Test
	public void aStatementThatDoesNotCompileIsSeenAndTheHooksExceptionReplacesItsError() {
		final boolean[] fails = {false};
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				seen.add("before " + sql);
				return bindArgs;
			}

			@Override
			public boolean rollsBackTransaction(Throwable thrown) {
				return thrown instanceof SQLiteFullException;
			}

			@Override
			public void statementNotCompiled(String databasePath, String sql, long sqlite3, Throwable thrown) {
				assertEquals(file.getPath(), databasePath);
				assertNotEquals(0, sqlite3);
				seen.add(sql + " " + thrown);
				if (fails[0]) {
					throw new SQLiteFullException("full");
				}
			}
		});
		SQLiteException e = assertThrows(SQLiteException.class, () -> db.execSQL("DELETE FROM missing"));
		SQLiteException e2 = assertThrows(SQLiteException.class, () -> db.rawQuery("SELECT x FROM t", null));
		assertEquals(Arrays.asList("DELETE FROM missing " + e, "SELECT x FROM t " + e2), seen);

		db.beginTransaction();
		db.execSQL("INSERT INTO t (n) VALUES (1)");
		fails[0] = true;
		assertThrows(SQLiteFullException.class, () -> db.execSQL("DELETE FROM missing"));
		SQLiteStatementHook.install(null);
		assertEquals(0, count());
		assertThrows(SQLiteException.class, () -> db.endTransaction());
	}

	@After
	public void close() {
		SQLiteStatementHook.install(null);
		db.close();
		SQLiteDatabase.deleteDatabase(file);
	}

	@Test
	public void everyKindOfStatementGivesItsResultAfterItRan() {
		recordAfter();
		db.execSQL("DELETE FROM t");
		try (SQLiteStatement s = db.compileStatement("INSERT INTO t (n) VALUES (2)")) {
			assertEquals(1, s.executeInsert());
		}
		try (SQLiteStatement s = db.compileStatement("INSERT INTO t (n) VALUES (3), (4)")) {
			s.execute();
		}
		try (SQLiteStatement s = db.compileStatement("UPDATE t SET n = n + 1")) {
			assertEquals(3, s.executeUpdateDelete());
		}
		try (SQLiteStatement s = db.compileStatement("SELECT 5000000000")) {
			assertEquals(5000000000L, s.simpleQueryForLong());
		}
		try (SQLiteStatement s = db.compileStatement("SELECT 'x'")) {
			assertEquals("x", s.simpleQueryForString());
		}
		assertEquals(Arrays.asList("DELETE FROM t 2 0 null", "INSERT INTO t (n) VALUES (2) 3 1 null",
				"INSERT INTO t (n) VALUES (3), (4) 0 0 null", "UPDATE t SET n = n + 1 2 3 null", "SELECT 5000000000 1 5000000000 null",
				"SELECT 'x' 0 0 null"), seen);
		db.execSQL("WITH RECURSIVE s(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < 3999)"
				+ " INSERT INTO t SELECT n, zeroblob(1024) FROM s");
		seen.clear();
		// Once, though it reads several windows, and with all of its rows
		try (Cursor c = db.rawQuery("SELECT n, b FROM t", null)) {
			while (c.moveToNext()) {
				c.getInt(0);
			}
			assertEquals(Collections.singletonList("SELECT n, b FROM t " + SQLiteStatementHook.RESULT_ROWS + " 4003 null"), seen);
			seen.clear();
			// Back at the start its rows are not counted again
			assertTrue(c.moveToFirst());
			assertEquals(Collections.singletonList("SELECT n, b FROM t 0 0 null"), seen);
		}
		seen.clear();
		SQLiteException e = assertThrows(SQLiteException.class, () -> db.execSQL("INSERT INTO t SELECT abs(-9223372036854775807 - 1), 1"));
		assertEquals(1, seen.size());
		assertTrue(seen.get(0), seen.get(0).endsWith(" 0 " + e));
	}

	@Test
	public void everyKindOfStatementIsSeenBeforeItRuns() {
		record();
		db.execSQL("INSERT INTO t (n) VALUES (?)", new Object[]{1});
		try (SQLiteStatement s = db.compileStatement("INSERT INTO t (n) VALUES (2)")) {
			s.executeInsert();
		}
		try (SQLiteStatement s = db.compileStatement("UPDATE t SET n = n + 1")) {
			s.executeUpdateDelete();
		}
		try (SQLiteStatement s = db.compileStatement("DELETE FROM t WHERE n < 0")) {
			s.execute();
		}
		try (SQLiteStatement s = db.compileStatement("SELECT count(*) FROM t")) {
			assertEquals(2, s.simpleQueryForLong());
		}
		try (SQLiteStatement s = db.compileStatement("SELECT 'x'")) {
			assertEquals("x", s.simpleQueryForString());
		}
		try (Cursor c = db.rawQuery("SELECT n FROM t WHERE n > ?", new String[]{"0"})) {
			assertEquals(2, c.getCount());
		}
		assertEquals(Arrays.asList("INSERT INTO t (n) VALUES (?) [1]", "INSERT INTO t (n) VALUES (2)",
				"UPDATE t SET n = n + 1", "DELETE FROM t WHERE n < 0", "SELECT count(*) FROM t", "SELECT 'x'",
				"SELECT n FROM t WHERE n > ? [0]"), seen);
	}

	@Before
	public void open() {
		file.getParentFile().mkdirs();
		SQLiteDatabase.deleteDatabase(file);
		db = SQLiteDatabase.openOrCreateDatabase(file, null);
		db.execSQL("CREATE TABLE t (n INTEGER, b BLOB)");
	}

	@Test
	public void openingAConnectionIsNotSeen() {
		db.close();
		record();
		db = SQLiteDatabase.openOrCreateDatabase(file, null);
		assertEquals(Collections.emptyList(), seen);
	}

	@Test
	public void otherValuesFromTheHookAreUsedForEveryWindowOfAQuery() {
		db.execSQL("WITH RECURSIVE s(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < 3999)"
				+ " INSERT INTO t SELECT n, zeroblob(1024) FROM s");
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				return new Object[]{100L};
			}
		});
		String[] args = {"0"};
		try (Cursor c = db.rawQuery("SELECT n + CAST(? AS INTEGER), b FROM t ORDER BY n", args)) {
			assertEquals(4000, c.getCount());
			SQLiteStatementHook.install(null);
			for (int i = 0; c.moveToNext(); i++) {
				assertEquals(i + 100, c.getInt(0));
			}
			// Back past a window, which reads the first one again
			assertTrue(c.moveToFirst());
			assertEquals(100, c.getInt(0));
		}
		assertEquals("0", args[0]);
	}

	@Test
	public void otherValuesFromTheHookAreUsedForThatRunOnly() {
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				return bindArgs == null ? null : new Object[]{7L, null};
			}
		});
		try (SQLiteStatement s = db.compileStatement("INSERT INTO t (n, b) VALUES (?, ?)")) {
			s.bindLong(1, 1);
			s.bindBlob(2, new byte[]{1});
			s.executeInsert();
			SQLiteStatementHook.install(null);
			s.executeInsert();
		}
		try (Cursor c = db.rawQuery("SELECT n, b FROM t ORDER BY rowid", null)) {
			c.moveToNext();
			assertEquals(7, c.getInt(0));
			assertTrue(c.isNull(1));
			c.moveToNext();
			assertEquals(1, c.getInt(0));
			assertEquals(1, c.getBlob(1).length);
		}
	}

	@Test
	public void theTransactionMethodsAreSeen() {
		record();
		db.beginTransaction();
		db.setTransactionSuccessful();
		db.endTransaction();
		db.beginTransactionNonExclusive();
		db.endTransaction();
		assertEquals(Arrays.asList("BEGIN EXCLUSIVE;", "COMMIT;", "BEGIN IMMEDIATE;", "ROLLBACK;"), seen);
	}

	private long count() {
		try (SQLiteStatement s = db.compileStatement("SELECT count(*) FROM t")) {
			return s.simpleQueryForLong();
		}
	}

	private void failAfter(String failing) {
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public void afterStatement(String databasePath, String sql, long sqlite3, int resultKind, long result, Throwable thrown) {
				if (sql.equals(failing)) {
					throw new IllegalStateException(sql);
				}
			}

			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				return bindArgs;
			}
		});
	}

	private void record() {
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				assertEquals(file.getPath(), databasePath);
				assertNotEquals(0, sqlite3);
				seen.add(sql + (bindArgs == null || bindArgs.length == 0 ? "" : " " + Arrays.toString(bindArgs)));
				return bindArgs;
			}
		});
	}

	private void recordAfter() {
		SQLiteStatementHook.install(new SQLiteStatementHook() {
			@Override
			public void afterStatement(String databasePath, String sql, long sqlite3, int resultKind, long result, Throwable thrown) {
				assertNotEquals(0, sqlite3);
				seen.add(sql + " " + resultKind + " " + result + " " + thrown);
			}

			@Override
			public Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3) {
				return bindArgs;
			}
		});
	}
}
