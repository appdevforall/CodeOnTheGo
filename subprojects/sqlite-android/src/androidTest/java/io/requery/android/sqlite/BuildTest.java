package io.requery.android.sqlite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.database.Cursor;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.requery.android.database.sqlite.SQLiteDatabase;
import java.io.File;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * What this module's build adds to requery's, checked in libsqlite3x.so on a phone (ADFA-7451). The desktop JVM can't load it, so this runs only as an instrumented test.
 */
@RunWith(AndroidJUnit4.class)
public class BuildTest {
	private static String queryString(SQLiteDatabase db, String sql) {
		try (Cursor c = db.rawQuery(sql, null)) {
			c.moveToFirst();
			return c.getString(0);
		}
	}

	private static String queryString(String sql) {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			return queryString(db, sql);
		} finally {
			db.close();
		}
	}

	@Test
	public void aCursorReadsMoreRowsThanOneWindowHolds() {
		// 4,000 rows of 1 KiB are about 4 MB, twice a 2 MB cursor window, so the cursor refills it
		int rows = 4000;
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			db.execSQL("CREATE TABLE t (n INTEGER, b BLOB)");
			db.execSQL("WITH RECURSIVE s(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < " + (rows - 1)
					+ ") INSERT INTO t SELECT n, zeroblob(1024) FROM s");
			try (Cursor c = db.rawQuery("SELECT n, b FROM t ORDER BY n", null)) {
				int expected = 0;
				while (c.moveToNext()) {
					assertEquals(expected++, c.getInt(0));
					assertEquals(1024, c.getBlob(1).length);
				}
				assertEquals(rows, expected);
			}
		} finally {
			db.close();
		}
	}

	@Test
	public void androidsOwnOptionsAreOn() {
		assertEquals("1", queryString("PRAGMA secure_delete"));
		assertEquals("1", queryString("PRAGMA legacy_alter_table"));
	}

	@Test
	public void dbstatIsBuiltIn() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			db.execSQL("CREATE TABLE t (x)");
			try (Cursor c = db.rawQuery("SELECT count(*) FROM dbstat WHERE name = 't'", null)) {
				c.moveToFirst();
				assertEquals(1, c.getInt(0));
			}
		} finally {
			db.close();
		}
	}

	@Test
	public void extraFunctionsGiveTheirResults() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			assertEquals("R163", queryString(db, "SELECT soundex('Robert')"));
			try (Cursor c = db.rawQuery("SELECT median(column1), percentile(column1, 50), percentile_cont(column1, 0.5),"
					+ " percentile_disc(column1, 0.5) FROM (VALUES (1), (2), (3), (4), (5))", null)) {
				c.moveToFirst();
				for (int i = 0; i < 4; i++) {
					assertEquals(3.0, c.getDouble(i), 0.0);
				}
			}
			// A unit square, counter-clockwise
			try (Cursor c = db.rawQuery("SELECT geopoly_area('[[0,0],[1,0],[1,1],[0,1],[0,0]]')", null)) {
				c.moveToFirst();
				assertEquals(1.0, c.getDouble(0), 1e-12);
			}

			db.execSQL("CREATE TABLE t (x)");
			db.execSQL("INSERT INTO t (x) VALUES ('a')");
			assertTrue(Long.parseLong(queryString(db, "SELECT sqlite_offset(x) FROM t")) > 0);
			assertTrue(Long.parseLong(queryString(db, "SELECT count(*) FROM bytecode('SELECT x FROM t')")) > 0);
			assertEquals("1", queryString(db, "SELECT count(*) FROM tables_used('SELECT x FROM t') WHERE name = 't'"));
			// It lists itself, at least
			assertTrue(Long.parseLong(queryString(db, "SELECT count(*) FROM sqlite_stmt")) > 0);
		} finally {
			db.close();
		}
	}

	@Test
	public void extraTablesAreRegisteredButNotRawPages() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			// SQLite registers carray the first time a statement names it, so first use it. With no
			// array bound from C it has no rows; without SQLITE_ENABLE_CARRAY this fails to prepare.
			assertEquals("0", queryString(db, "SELECT count(*) FROM carray(NULL, 0)"));
			for (String module : new String[]{"carray", "geopoly", "bytecode", "tables_used", "sqlite_stmt", "dbstat"}) {
				assertEquals(module, "1", queryString(db, "SELECT count(*) FROM pragma_module_list WHERE name = '" + module + "'"));
			}
			// SQLITE_ENABLE_DBPAGE_VTAB stays off: sqlite_dbpage writes raw pages
			assertEquals("0", queryString(db, "SELECT count(*) FROM pragma_module_list WHERE name = 'sqlite_dbpage'"));
		} finally {
			db.close();
		}
	}

	@Test
	public void mathFunctionsAreBuiltIn() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try (Cursor c = db.rawQuery("SELECT sqrt(4), pi(), pow(2, 10), ln(1)", null)) {
			c.moveToFirst();
			assertEquals(2.0, c.getDouble(0), 0.0);
			assertEquals(Math.PI, c.getDouble(1), 1e-15);
			assertEquals(1024.0, c.getDouble(2), 0.0);
			assertEquals(0.0, c.getDouble(3), 0.0);
		} finally {
			db.close();
		}
	}

	@Test
	public void fts4UsesAndroidsQuerySyntax() {
		// Without requery's SQLITE_ENABLE_FTS3_PARENTHESIS, as in Android's SQLite: -word excludes, and AND and
		// NOT are words to search for
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			db.execSQL("CREATE VIRTUAL TABLE t USING fts4(x)");
			db.execSQL("INSERT INTO t (x) VALUES ('apple'), ('apple banana'), ('apple not banana')");
			String matches = "SELECT group_concat(x, '|') FROM t WHERE t MATCH ";
			assertEquals("apple", queryString(db, matches + "'apple -banana'"));
			assertEquals("apple not banana", queryString(db, matches + "'apple NOT banana'"));
			assertEquals("0", queryString(db, "SELECT count(*) FROM t WHERE t MATCH 'apple AND banana'"));
		} finally {
			db.close();
		}
	}

	@Test
	public void newDatabasesUse4096BytePages() {
		// patches/0001-default-page-size-4096.patch; requery's own default is 1024
		Context context = ApplicationProvider.getApplicationContext();
		File file = new File(context.getCacheDir(), "page-size-test.db");
		SQLiteDatabase.deleteDatabase(file);
		SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null);
		try {
			db.execSQL("CREATE TABLE t (x)");
			try (Cursor c = db.rawQuery("PRAGMA page_size", null)) {
				c.moveToFirst();
				assertEquals(4096, c.getInt(0));
			}
		} finally {
			db.close();
			SQLiteDatabase.deleteDatabase(file);
		}
	}

	@Test
	public void newDatabasesVacuumAutomatically() {
		// SQLITE_DEFAULT_AUTOVACUUM=1, which the index databases rely on to give back freed pages
		Context context = ApplicationProvider.getApplicationContext();
		File file = new File(context.getCacheDir(), "auto-vacuum-test.db");
		SQLiteDatabase.deleteDatabase(file);
		SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null);
		try {
			db.execSQL("CREATE TABLE t (x)");
			assertEquals("1", queryString(db, "PRAGMA auto_vacuum"));
		} finally {
			db.close();
			SQLiteDatabase.deleteDatabase(file);
		}
	}

	@Test
	public void requerysOwnOptionsAreOn() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			// Each fails to prepare if its option is off
			db.execSQL("CREATE VIRTUAL TABLE f5 USING fts5(body)");
			db.execSQL("CREATE VIRTUAL TABLE f4 USING fts4(body)");
			db.execSQL("CREATE VIRTUAL TABLE r USING rtree(id, minX, maxX)");
			db.execSQL("INSERT INTO f5 (body) VALUES ('hello world')");
			assertEquals("1", queryString(db, "SELECT count(*) FROM f5 WHERE f5 MATCH 'world'"));
			// JSON is built in since SQLite 3.38, so SQLITE_ENABLE_JSON1 does nothing: this only checks it works
			assertEquals("2", queryString(db, "SELECT json_extract('{\"a\": 2}', '$.a')"));
		} finally {
			db.close();
		}
	}

	@Test
	public void sqliteIsTheVendoredVersion() {
		// vendor.sh's SQLITE_VERSION
		assertEquals("3.54.1", queryString("SELECT sqlite_version()"));
	}

	@Test
	public void viewsHaveRowids() {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			db.execSQL("CREATE TABLE t (x)");
			db.execSQL("INSERT INTO t (x) VALUES ('a')");
			db.execSQL("CREATE VIEW v AS SELECT x FROM t");
			// Without SQLITE_ALLOW_ROWID_IN_VIEW this fails to prepare: no such column: rowid
			try (Cursor c = db.rawQuery("SELECT rowid FROM v", null)) {
				assertEquals(1, c.getCount());
			}
		} finally {
			db.close();
		}
	}
}
