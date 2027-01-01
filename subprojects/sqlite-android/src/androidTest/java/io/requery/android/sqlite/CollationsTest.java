package io.requery.android.sqlite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.fail;

import android.content.Context;
import android.database.Cursor;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.requery.android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Android's LOCALIZED and UNICODE collations in our SQLite (ADFA-7948), checked against Android's SQLite on the same phone.
 */
@RunWith(AndroidJUnit4.class)
public class CollationsTest {
	private static final String TAG = "CollationsTest";

	private static final Locale GERMAN = new Locale("de", "DE");

	private static final Locale SWEDISH = new Locale("sv", "SE");

	/**
	 * German and Swedish first; then English, and languages that sort in a way of their own: "ch" is one letter in Czech, and Turkish has a dotless i. Android's LOCALIZED ignores the last two's script and extension: it sorts Serbian in Latin script as Serbian in Cyrillic, and German phone book order as German.
	 */
	private static final Locale[] LOCALES = {GERMAN, SWEDISH, Locale.US, new Locale("cs", "CZ"), new Locale("tr", "TR"), Locale.JAPAN,
			Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE, Locale.forLanguageTag("sr-Latn-RS"), Locale.forLanguageTag("de-DE-u-co-phonebk")};

	private static final String[] NAMES = {"", " ", "-", "1", "10", "2", "Ana", "ana", "ANA", "Aná", "An-a", "An a", "Anna", "Zoe", "zoe", "Zoé",
			"Zoë", "Ärger", "Arger", "Aerger", "ärger", "Öl", "Ol", "Oel", "Straße", "Strasse", "STRASSE", "Müller", "Muller", "Mueller", "MÜLLER",
			"Åberg", "Aaberg", "Aberg", "åberg", "Ängström", "Angstrom", "Öberg", "Oberg", "Wall", "Vall", "Zäta", "Øst", "Æble", "chata", "cihla",
			"hora", "Ilgaz", "ılgaz", "İzmir", "izmir", "あい", "アイ", "ｱｲ", "東京", "北京", "上海", "\uD83D\uDE00", "e\u0301t", "\u00E9t", "et", "čaj", "ćup", "cvet", "džep", "ljubav", "šal", "žaba", "чај", "ћуп", "љубав", "шал", "жаба"};

	private static final String SORT = "SELECT n FROM t ORDER BY n COLLATE %s, n";

	private static final String COMPARE_ALL = "SELECT a.n || ' | ' || b.n || ' | ' || ((a.n < b.n COLLATE %1$s) - (a.n > b.n COLLATE %1$s))"
			+ " FROM t a, t b ORDER BY a.rowid, b.rowid";

	private static android.database.sqlite.SQLiteDatabase androids(Locale locale) {
		android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.create(null);
		db.setLocale(locale);
		db.execSQL("CREATE TABLE t (n TEXT)");
		for (String name : NAMES) {
			db.execSQL("INSERT INTO t VALUES (?)", new Object[]{name});
		}
		return db;
	}

	/**
	 * Fails with the first differences only: the test runner cuts off a message that holds both lists.
	 */
	private static void assertSame(String what, List<String> androids, List<String> ours) {
		assertEquals(what + ": number of rows", androids.size(), ours.size());
		int count = 0;
		StringBuilder differences = new StringBuilder();
		for (int i = 0; i < androids.size(); i++) {
			if (!androids.get(i).equals(ours.get(i)) && ++count <= 10) {
				differences.append("\nAndroid's: ").append(androids.get(i)).append("   ours: ").append(ours.get(i));
			}
		}
		if (count > 0) {
			fail(what + ": " + count + " of " + androids.size() + " rows differ" + differences);
		}
	}

	private static SQLiteDatabase ours(Locale locale) {
		SQLiteDatabase db = SQLiteDatabase.create(null);
		db.setLocale(locale);
		db.execSQL("CREATE TABLE t (n TEXT)");
		for (String name : NAMES) {
			db.execSQL("INSERT INTO t VALUES (?)", new Object[]{name});
		}
		return db;
	}

	private static List<String> strings(Cursor cursor) {
		try (Cursor c = cursor) {
			List<String> strings = new ArrayList<>();
			while (c.moveToNext()) {
				strings.add(c.getString(0));
			}
			return strings;
		}
	}

	private Locale defaultLocale;

	private File file;

	@Test
	public void aLocaleChangeRebuildsLocalizedIndexes() {
		SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null);
		try {
			db.setLocale(SWEDISH);
			db.execSQL("CREATE TABLE t (n TEXT)");
			db.execSQL("CREATE INDEX i ON t (n COLLATE LOCALIZED)");
			for (String name : NAMES) {
				db.execSQL("INSERT INTO t VALUES (?)", new Object[]{name});
			}
			db.setLocale(GERMAN);
			assertEquals(Arrays.asList("ok"), strings(db.rawQuery("PRAGMA integrity_check", null)));
			assertEquals(Arrays.asList("Zäta"), strings(db.rawQuery("SELECT n FROM t WHERE n = 'zata' COLLATE LOCALIZED", null)));
		} finally {
			db.close();
		}
	}

	@Test
	public void anIndexThatAndroidBuiltIsInOurOrder() {
		android.database.sqlite.SQLiteDatabase theirs = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null);
		try {
			theirs.setLocale(Locale.getDefault());
			theirs.execSQL("CREATE TABLE t (n TEXT)");
			theirs.execSQL("CREATE INDEX l ON t (n COLLATE LOCALIZED)");
			theirs.execSQL("CREATE INDEX u ON t (n COLLATE UNICODE)");
			for (String name : NAMES) {
				theirs.execSQL("INSERT INTO t VALUES (?)", new Object[]{name});
			}
		} finally {
			theirs.close();
		}
		SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
		try {
			assertEquals(Arrays.asList("ok"), strings(db.rawQuery("PRAGMA integrity_check", null)));
		} finally {
			db.close();
		}
	}

	@Before
	public void before() {
		defaultLocale = Locale.getDefault();
		// Android 9's Java ICU misreads a default locale with an extension if that is the first locale with one in the process (see README.md). This one comes first, and isn't the default.
		Collator.getInstance(Locale.forLanguageTag("es-ES-u-co-trad"));
		Context context = ApplicationProvider.getApplicationContext();
		file = context.getDatabasePath("collations.db");
		file.getParentFile().mkdirs();
		SQLiteDatabase.deleteDatabase(file);
	}

	@After
	public void cleanUp() {
		Locale.setDefault(defaultLocale);
		SQLiteDatabase.deleteDatabase(file);
	}

	@Test
	public void localizedFollowsTheLanguageAndIgnoresCaseAndAccents() {
		SQLiteDatabase db = ours(SWEDISH);
		try {
			String sql = "SELECT n FROM t WHERE n IN ('Zoe', 'Öberg', 'Ängström', 'Åberg') ORDER BY n COLLATE LOCALIZED";
			assertEquals(Arrays.asList("Zoe", "Åberg", "Ängström", "Öberg"), strings(db.rawQuery(sql, null)));
			db.setLocale(GERMAN);
			assertEquals(Arrays.asList("Åberg", "Ängström", "Öberg", "Zoe"), strings(db.rawQuery(sql, null)));
			assertEquals(Arrays.asList("Ana", "ana", "ANA", "Aná"),
					strings(db.rawQuery("SELECT n FROM t WHERE n = 'ana' COLLATE LOCALIZED ORDER BY rowid", null)));
		} finally {
			db.close();
		}
	}

	@Test
	public void localizedGivesAndroidsOrder() {
		for (Locale locale : LOCALES) {
			checkAgainstAndroid("LOCALIZED", locale);
		}
	}

	/**
	 * Writes the time of a sort of 100,000 rows by each SQLite to the log. It checks only that both give the same order.
	 */
	@Test
	public void sortTime() {
		String fill = "WITH RECURSIVE s(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM s WHERE i < 99999)"
				+ " INSERT INTO r SELECT (SELECT n FROM t WHERE rowid = 7 + i * 7919 % 50) || ' ' || (i * 7919 % 100003) FROM s";
		String sort = "SELECT group_concat(n) FROM (SELECT n FROM r ORDER BY n COLLATE LOCALIZED, n LIMIT 50 OFFSET 99000)";
		SQLiteDatabase db = ours(GERMAN);
		android.database.sqlite.SQLiteDatabase theirs = androids(GERMAN);
		try {
			db.execSQL("CREATE TABLE r (n TEXT)");
			db.execSQL(fill);
			theirs.execSQL("CREATE TABLE r (n TEXT)");
			theirs.execSQL(fill);
			for (int run = 1; run <= 3; run++) {
				long start = SystemClock.elapsedRealtime();
				List<String> expected = strings(theirs.rawQuery(sort, null));
				long between = SystemClock.elapsedRealtime();
				List<String> actual = strings(db.rawQuery(sort, null));
				long end = SystemClock.elapsedRealtime();
				Log.i(TAG, "sort of 100,000 rows, run " + run + ": Android's SQLite " + (between - start) + " ms, ours " + (end - between) + " ms");
				assertEquals(expected, actual);
			}
		} finally {
			db.close();
			theirs.close();
		}
	}

	@Test
	public void unicodeFollowsTheDefaultLocaleAndTellsCaseAndAccentsApart() {
		for (Locale locale : LOCALES) {
			Locale.setDefault(locale);
			checkAgainstAndroid("UNICODE", locale);
		}
		SQLiteDatabase db = SQLiteDatabase.create(null);
		try {
			for (String other : new String[]{"Ana", "aná"}) {
				assertNotEquals("1", strings(db.rawQuery("SELECT 'ana' = '" + other + "' COLLATE UNICODE", null)).get(0));
			}
		} finally {
			db.close();
		}
	}

	private void checkAgainstAndroid(String collation, Locale locale) {
		android.database.sqlite.SQLiteDatabase theirs = androids(locale);
		SQLiteDatabase db = ours(locale);
		try {
			for (String sql : new String[]{COMPARE_ALL, SORT}) {
				String query = String.format(Locale.ROOT, sql, collation);
				assertSame(collation + " in " + locale, strings(theirs.rawQuery(query, null)), strings(db.rawQuery(query, null)));
			}
		} finally {
			db.close();
			theirs.close();
		}
	}
}
