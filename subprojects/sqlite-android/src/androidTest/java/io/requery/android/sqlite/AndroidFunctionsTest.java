package io.requery.android.sqlite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.database.Cursor;
import android.os.Build;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.requery.android.database.sqlite.SQLiteCustomExtension;
import io.requery.android.database.sqlite.SQLiteDatabase;
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Android's own SQL functions in our SQLite (ADFA-7457), checked against Android's SQLite on the same phone where it has them too.
 */
@RunWith(AndroidJUnit4.class)
public class AndroidFunctionsTest {
	/**
	 * AOSP's own cases for the phone-number comparison (android/*PhoneNumberUtilsTest.cpp), except NULL and the ones AOSP comments out there.
	 */
	/**
	 * Whether to also check the phone's own SQLite: on Android 9 and later, which CoGo needs and which these results were checked on. Older Android may have an older AOSP comparator with other results.
	 */
	private static final boolean COMPARE_WITH_ANDROID = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;

	private static final Case[] CASES = {
			new Case("", "", true, true),
			new Case("999", "999", true, true),
			new Case("119", "119", true, true),
			new Case("123456789", "923456789", true, false),
			new Case("123456789", "123456781", true, false),
			new Case("123456789", "1234567890", true, false),
			new Case("123456789", "0123456789", true, false),
			new Case("650-253-0000", "6502530000", true, true),
			new Case("650-253-0000", "650 253 0000", true, true),
			new Case("650 253 0000", "6502530000", true, true),
			new Case("650-253-0000", "1-650-253-0000", true, true),
			new Case("650-253-0000", "   1-650-253-0000", true, true),
			new Case("650-253-0000", "11-650-253-0000", true, false),
			new Case("650-253-0000", "0-650-253-0000", true, false),
			new Case("555-4141", "+1-700-555-4141", true, false),
			new Case("+1 650-253-0000", "6502530000", true, true),
			new Case("001 650-253-0000", "6502530000", true, true),
			new Case("0111 650-253-0000", "6502530000", true, true),
			new Case("+19012345678", "+819012345678", true, false),
			new Case("+31771234567", "0771234567", true, true),
			new Case("090-1234-5678", "+819012345678", true, true),
			new Case("090(1234)5678", "+819012345678", true, true),
			new Case("090-1234-5678", "+81-90-1234-5678", true, true),
			new Case("+819012345678", "090-1234-5678", true, true),
			new Case("+819012345678", "090(1234)5678", true, true),
			new Case("+81-90-1234-5678", "090-1234-5678", true, true),
			new Case("+79161234567", "89161234567", true, true),
			new Case("+33123456789", "0123456789", true, true),
			new Case("+31771234567", "0771234567", true, true),
			new Case("090-1234-5678", "90-1234-5678", true, false),
			new Case("090-1234-5678", "080-1234-5678", true, false),
			new Case("090-1234-5678", "190-1234-5678", true, false),
			new Case("090-1234-5678", "890-1234-5678", true, false),
			new Case("080-1234-5678", "+819012345678", true, false),
			new Case("+81-90-1234-5678", "+81-090-1234-5678", true, false),
			new Case("+593(800)123-1234", "8001231234", true, true),
			new Case("008001231234", "8001231234", true, false),
			new Case("+66811234567", "166811234567", true, true),
			new Case("080-1234-5678", "+819012345678", true, false),
			new Case("650-000-3456", "16500003456", true, true),
			new Case("011 1 7005554141", "+17005554141", true, true),
			new Case("011 11 7005554141", "+17005554141", true, false),
			new Case("+44 207 792 3490", "00 207 792 3490", true, false),
			new Case("16610001234", "6610001234", true, true),
			new Case("abcd", "bcde", true, false),
			new Case("1-800-flowers", "800-flowers", true, true),
			new Case("1-800-flowers", "1-800-abcdefg", true, false),
			new Case("550-450-3605", "+14504503605", true, false),
			new Case("550-450-3605", "+15404503605", true, false),
			new Case("550-450-3605", "+15514503605", true, false),
			new Case("5504503605", "+14504503605", true, false),
			new Case("+14504503605", "550-450-3605", true, false),
			new Case("+15404503605", "550-450-3605", true, false),
			new Case("+15514503605", "550-450-3605", true, false),
			new Case("+14504503605", "5504503605", true, false),
			new Case("84951234567", "+84951234567", true, false),
			new Case("88001234567", "+88001234567", true, false),
			new Case("", "", false, false),
			new Case("999", "999", false, true),
			new Case("119", "119", false, true),
			new Case("123456789", "923456789", false, false),
			new Case("123456789", "123456781", false, false),
			new Case("123456789", "1234567890", false, false),
			new Case("123456789", "0123456789", false, true),
			new Case("650-253-0000", "6502530000", false, true),
			new Case("650-253-0000", "650 253 0000", false, true),
			new Case("650 253 0000", "6502530000", false, true),
			new Case("650-253-0000", "1-650-253-0000", false, true),
			new Case("650-253-0000", "   1-650-253-0000", false, true),
			new Case("650-253-0000", "11-650-253-0000", false, true),
			new Case("650-253-0000", "0-650-253-0000", false, true),
			new Case("555-4141", "+1-700-555-4141", false, true),
			new Case("+1 650-253-0000", "6502530000", false, true),
			new Case("001 650-253-0000", "6502530000", false, true),
			new Case("0111 650-253-0000", "6502530000", false, true),
			new Case("+19012345678", "+819012345678", false, false),
			new Case("+31771234567", "0771234567", false, true),
			new Case("090-1234-5678", "+819012345678", false, true),
			new Case("090(1234)5678", "+819012345678", false, true),
			new Case("090-1234-5678", "+81-90-1234-5678", false, true),
			new Case("+819012345678", "090-1234-5678", false, true),
			new Case("+819012345678", "090(1234)5678", false, true),
			new Case("+81-90-1234-5678", "090-1234-5678", false, true),
			new Case("+79161234567", "89161234567", false, true),
			new Case("+33123456789", "0123456789", false, true),
			new Case("+36 1 234 5678", "06 1234-5678", false, true),
			new Case("+52 55 1234 5678", "01 55 1234 5678", false, true),
			new Case("+976 1 123 4567", "01 1 23 4567", false, true),
			new Case("+976 2 234 5678", "02 2 34 5678", false, true),
			new Case("+31771234567", "0771234567", false, true),
			new Case("+818012345678", "+819012345678", false, false),
			new Case("+819012345678", "+819012345678", false, true),
			new Case("090-1234-5678", "90-1234-5678", false, true),
			new Case("090-1234-5678", "080-1234-5678", false, false),
			new Case("090-1234-5678", "190-1234-5678", false, false),
			new Case("090-1234-5678", "890-1234-5678", false, false),
			new Case("080-1234-5678", "+819012345678", false, false),
			new Case("+81-90-1234-5678", "+81-090-1234-5678", false, false),
			new Case("+593(800)123-1234", "8001231234", false, true),
			new Case("008001231234", "8001231234", false, true),
			new Case("+66811234567", "166811234567", false, true),
			new Case("650-000-3456", "16500003456", false, true),
			new Case("011 1 7005554141", "+17005554141", false, true),
			new Case("011 11 7005554141", "+17005554141", false, false),
			new Case("+44 207 792 3490", "00 207 792 3490", false, true),
			new Case("16610001234", "6610001234", false, true),
			new Case("abcd", "bcde", false, true),
			new Case("1-800-flowers", "800-flowers", false, false),
			new Case("290-1234-5678", "+819012345678", false, false),
			new Case("+819012345678", "290-1234-5678", false, false),
			new Case("0550-450-3605", "+15504503605", false, true),
			new Case("550-450-3605", "+14504503605", false, false),
			new Case("550-450-3605", "+15404503605", false, false),
			new Case("550-450-3605", "+15514503605", false, false),
			new Case("5504503605", "+14504503605", false, false),
			new Case("+14504503605", "550-450-3605", false, false),
			new Case("+15404503605", "550-450-3605", false, false),
			new Case("+15514503605", "550-450-3605", false, false),
			new Case("+14504503605", "5504503605", false, false)
	};

	private static final String[] NUMBERS = {"", "+1 (650) 253-0000", "650-253-0000,123", "*#06#", "+81-90-1234-5678;p",
			"N123", "1-800-FLOWERS", "++12", "1234567890123456789012345678901234567890123456789"};

	private static String query(android.database.sqlite.SQLiteDatabase db, String sql, String... args) {
		try (Cursor c = db.rawQuery(sql, args)) {
			c.moveToFirst();
			return c.getString(0);
		}
	}

	private static String query(SQLiteDatabase db, String sql, Object... args) {
		try (Cursor c = db.rawQuery(sql, args)) {
			c.moveToFirst();
			return c.getString(0);
		}
	}

	private SQLiteDatabase ours;

	private android.database.sqlite.SQLiteDatabase androids;

	@After
	public void close() {
		ours.close();
		androids.close();
	}

	@Test
	public void deleteFileIsAbsent() {
		try {
			query(ours, "SELECT _DELETE_FILE('/sdcard/x')");
			fail("_DELETE_FILE ran");
		} catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("no such function: _DELETE_FILE"));
		}
	}

	@Test
	public void loadExtensionStaysOffInSql() {
		// Loading an extension from Java must not turn on SQL's load_extension(), with which any SQL
		// could load native code. sqlite3_initialize stands in for an extension's entry point: it is
		// exported, ignores the arguments and returns SQLITE_OK.
		SQLiteDatabaseConfiguration config = new SQLiteDatabaseConfiguration(SQLiteDatabaseConfiguration.MEMORY_DB_PATH,
				SQLiteDatabase.CREATE_IF_NECESSARY);
		config.customExtensions.add(new SQLiteCustomExtension("libsqlite3x.so", "sqlite3_initialize"));
		SQLiteDatabase db = SQLiteDatabase.openDatabase(config, null, null);
		try {
			query(db, "SELECT load_extension('libsqlite3x.so', 'sqlite3_initialize')");
			fail("SQL load_extension() ran");
		} catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("not authorized"));
		} finally {
			db.close();
		}
	}

	@Before
	public void open() {
		ours = SQLiteDatabase.create(null);
		androids = android.database.sqlite.SQLiteDatabase.create(null);
	}

	@Test
	public void phoneNumbersEqualGivesAospsResults() {
		for (Case c : CASES) {
			String sql = c.strict ? "SELECT PHONE_NUMBERS_EQUAL(?, ?, 1)" : "SELECT PHONE_NUMBERS_EQUAL(?, ?)";
			String expected = c.equal ? "1" : "0";
			assertEquals(c.toString(), expected, query(ours, sql, c.a, c.b));
			if (COMPARE_WITH_ANDROID) {
				assertEquals(c + " on Android's SQLite", expected, query(androids, sql, c.a, c.b));
			}
		}
	}

	@Test
	public void phoneNumbersEqualOfNullIsNull() {
		assertNull(query(ours, "SELECT PHONE_NUMBERS_EQUAL(NULL, '1')"));
		assertNull(query(ours, "SELECT PHONE_NUMBERS_EQUAL('1', NULL, 1)"));
	}

	@Test
	public void phoneNumbersEqualWithMinMatchSevenIsTheLooseComparison() {
		// AOSP's loose comparison needs 7 matching digits, so a min_match of 7 changes nothing
		for (Case c : CASES) {
			assertEquals(c.toString(), query(ours, "SELECT PHONE_NUMBERS_EQUAL(?, ?)", c.a, c.b),
					query(ours, "SELECT PHONE_NUMBERS_EQUAL(?, ?, 0, 7)", c.a, c.b));
		}
		// '0000' matches all 4 of its digits: too few for the loose comparison, enough for a min_match of 4
		assertEquals("0", query(ours, "SELECT PHONE_NUMBERS_EQUAL('0000', '6502530000')"));
		assertEquals("1", query(ours, "SELECT PHONE_NUMBERS_EQUAL('0000', '6502530000', 0, 4)"));
		// A non-zero strict ignores min_match
		assertEquals("0", query(ours, "SELECT PHONE_NUMBERS_EQUAL('0000', '6502530000', 1, 4)"));
	}

	@Test
	public void phoneNumberStrippedReversedMatchesAndroids() {
		for (String n : NUMBERS) {
			if (COMPARE_WITH_ANDROID) {
				assertEquals(n, query(androids, "SELECT _PHONE_NUMBER_STRIPPED_REVERSED(?)", n),
						query(ours, "SELECT _PHONE_NUMBER_STRIPPED_REVERSED(?)", n));
			}
		}
		assertEquals("00003520561+", query(ours, "SELECT _PHONE_NUMBER_STRIPPED_REVERSED('+1 (650) 253-0000')"));
	}

	private static final class Case {
		final String a;
		final String b;
		final boolean strict;
		final boolean equal;

		Case(String a, String b, boolean strict, boolean equal) {
			this.a = a;
			this.b = b;
			this.strict = strict;
			this.equal = equal;
		}

		@Override
		public String toString() {
			return (strict ? "strict " : "loose ") + "'" + a + "' vs '" + b + "'";
		}
	}
}
