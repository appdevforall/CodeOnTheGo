# sqlite-android

requery's [sqlite-android](https://github.com/requery/sqlite-android), built here on SQLite 3.54.1 (ADFA-7451). It is an SQLite for Android apps that is not the phone's own: the `io.requery.android.database` classes, Android's `SQLiteDatabase` API, and `RequerySQLiteOpenHelperFactory` for Room and other `SupportSQLiteOpenHelper` users, over `libsqlite3x.so`. Apps built with Code on the Go use it: the JavaScript-in-SQLite template, because sqlite-js is an extension that the phone's SQLite won't load, and the SQLite debugger, which runs inside `libsqlite3x.so`.

requery's latest release, 3.49.0, ships SQLite 3.49.0, and requery has released no newer SQLite. So this module builds requery's 3.49.0 sources on a newer SQLite amalgamation, and from now on we update SQLite ourselves, including for security releases.

`createSqliteAndroidAar` writes `build/libs/sqlite-android.aar`. The manual `release-sqlite-android.yml` workflow builds it from `main` and publishes it to the moving `sqlite-android-latest` release, from which dev-assets fetches it into the templates.

## Contents

- `upstream/requery/`: requery's sqlite-android 3.49.0 release (Apache-2.0): its `LICENSE`, the Java sources, the JNI glue in `jni/sqlite/`, the manifest and the keep rules. Only those files. requery's unreleased master (`0bbaa7a8b`, SQLite 3.50.4) differs from 3.49.0 only in build files and the SQLite version, so this is the same Java and JNI code.
- `upstream/aosp/`: three files from AOSP's `external/sqlite` (Apache-2.0) at commit `38878b88`, the one `AOSP_COMMIT` names: Android's phone-number comparison (`PhoneNumberUtils.cpp`, `PhoneNumberUtils.h`, `OldPhoneNumberUtils.cpp`). Its `NOTICE` goes to `META-INF`. See Android's SQL functions.
- `upstream/sqlite/`: `sqlite3.c`, `sqlite3.h` and `sqlite3ext.h` from the SQLite 3.54.1 amalgamation. SQLite is in the public domain.
- `patches/`: our changes to requery's files, which `vendor.sh` applies in order. `0001-default-page-size-4096.patch` makes new databases use 4096-byte pages instead of 1024; see Page size. `0002-register-android-functions.patch` turns on, in requery's `nativeOpen`, the call that registers Android's own SQL functions on each connection, which requery left disabled, and points it at ours. `0003-load-extension-c-api-only.patch` makes loading an extension from Java (`customExtensions`) turn on only SQLite's C function for it, not also the SQL function `load_extension()`, which in requery stayed on afterwards and let any SQL run on that database load native code. `0004-android-collations.patch` removes requery's `LOCALIZED`, which compares bytes, and registers ours and `UNICODE`; see Android's collations.
- `src/main/cpp/cogo_android.cpp`: Android's own SQL functions, ported from AOSP's `sqlite3_android.cpp`. See Android's SQL functions.
- `src/main/cpp/cogo_collations.cpp`: Android's `LOCALIZED` and `UNICODE` collations. See Android's collations.
- `src/main/cpp/CMakeLists.txt`: the build of `libsqlite3x.so`, with requery's compile options (from its `jni/sqlite/Android.mk`) except one, eight sets of SQLite functions no Android SQLite has, four of Android's own options, and what building with CMake instead of ndk-build needs. See Compile options.
- `src/main/resources/META-INF/`: requery's license (it has no NOTICE file), AOSP's `external/sqlite` NOTICE and SQLite's public-domain notice, which `vendor.sh` writes and which go into every app that uses the AAR.

The AAR has `libsqlite3x.so` for arm64-v8a and armeabi-v7a, the ABIs of the phones CoGo and the apps it builds run on, in one artifact, so this module has no v7/v8 flavors. Its minSdk is requery's, 21, and it does not need core-library desugaring (see `AndroidModuleConf`). The library and the classes keep requery's names, so code written for requery's AAR works unchanged.

## Page size

requery's `SQLiteConnection` sets `PRAGMA page_size` to `SQLiteGlobal.getDefaultPageSize()` each time it opens a connection, before it turns on WAL and before it writes the `android_metadata` table. In 3.49.0 that returns 1024, so every database requery creates has 1 KiB pages, and a caller can't choose otherwise when it creates one. Changing it later means rewriting the whole file: `VACUUM` applies a new `PRAGMA page_size`, but not in WAL mode, where only `VACUUM INTO` a new file does. The 1024 comes from SQLite's own Android bindings, from which requery's first commit (2016) took these classes. Android's `SQLiteGlobal` returns the `/data` file system's block size, unless the hidden `debug.sqlite.pagesize` property overrides it. The bindings can't read that property, and return 1024 instead, still computing the block size and then ignoring it. Neither project says why 1024. Our patch makes it 4096, SQLite's own default and the page size of the phone's SQLite on the Galaxy J7. At 1 KiB, CoGo's symbol index on the J7 was 37% larger (ADFA-7436, comment 41961), and ADFA-7433 chose 4 KiB pages (comment 41934).

It applies only to databases created after the change: the page size of an existing file stays as it is. That includes apps built with CoGo that update the AAR: their existing databases keep 1 KiB pages, and new ones get 4 KiB.

## Compile options

requery's, except one, plus some that requery's build doesn't set.

Ours: SQLite functions that no Android SQLite has, so SQL that uses them works only on this one.

- `SQLITE_ENABLE_MATH_FUNCTIONS`: `sqrt()`, `pow()`, `ln()`, `pi()` and SQLite's other math functions.
- `SQLITE_SOUNDEX`: `soundex()`.
- `SQLITE_ENABLE_PERCENTILE`: `median()`, `percentile()`, `percentile_cont()` and `percentile_disc()`.
- `SQLITE_ENABLE_CARRAY`: the `carray()` table of a C array, which needs a pointer bound from C.
- `SQLITE_ENABLE_GEOPOLY`: the `geopoly` table and the `geopoly_*()` functions, built on R*Tree.
- `SQLITE_ENABLE_OFFSET_SQL_FUNC`: `sqlite_offset()`, the byte offset in the database file of the record a column's value is read from.
- `SQLITE_ENABLE_BYTECODE_VTAB`: the `bytecode()` and `tables_used()` tables of a statement's program.
- `SQLITE_ENABLE_STMTVTAB`: the `sqlite_stmt` table of the connection's prepared statements.

Not `SQLITE_ENABLE_DBPAGE_VTAB`: its `sqlite_dbpage` table writes raw pages, and the SQLite debugger lets agents run SQL. Not `SQLITE_ENABLE_ORDERED_SET_AGGREGATES` (the standard `WITHIN GROUP` syntax) either: it changes SQLite's grammar, and the amalgamation's parser is generated without it, so defining it here would do nothing.

Android's: matching what Android's own SQLite has.

- `SQLITE_SECURE_DELETE`: deleted content is overwritten with zeros, as Android's SQLite does from Android 9. Deletes and `DROP TABLE` write more; `PRAGMA secure_delete` changes it per connection.
- `SQLITE_ENABLE_DBSTAT_VTAB`: the `dbstat` table of page and space use per table and index, as Android's SQLite has from Android 13.
- `SQLITE_DEFAULT_LEGACY_ALTER_TABLE`: `ALTER TABLE ... RENAME` behaves as it did before SQLite 3.24.0 (the compatibility notice in SQLite's `ALTER TABLE` documentation says how), as on Android 13 and later. Android 9's SQLite 3.22.0 always worked this way.
- `SQLITE_ALLOW_ROWID_IN_VIEW`: `SELECT rowid FROM` a view works, as on Android 14 and later. Android 9's SQLite 3.22.0 always allowed it.

Not requery's `SQLITE_ENABLE_FTS3_PARENTHESIS` (ADFA-7905), which selects the enhanced query syntax of FTS3 and FTS4. Android's SQLite uses the standard syntax, and the same `MATCH` finds different rows in each: `apple -banana` leaves out rows with "banana" only in the standard syntax, while `apple AND banana` and `apple NOT banana` are operators only in the enhanced one, and search for the words "and" and "not" in the standard one. An app that used the enhanced syntax with an earlier AAR must rewrite those searches: a space instead of `AND`, `-word` instead of `NOT word`. FTS5 has its own syntax and does not change.

These of requery's matter to anyone moving a database from the phone's SQLite to this one:

- `SQLITE_DEFAULT_AUTOVACUUM=1`: new databases use full auto-vacuum, so pages freed by a delete go back to the file system at each commit. The phone's SQLite did the same on the Galaxy J7 and the Note 20 (ADFA-7433).
- `SQLITE_DEFAULT_JOURNAL_SIZE_LIMIT=1048576`: a journal or write-ahead log is cut back to 1 MiB when it is reset. requery's Java then sets 512 KiB on each connection, as Android does.
- `SQLITE_TEMP_STORE=3`: temporary tables and indexes are always in memory.
- requery's Java sets synchronous NORMAL in WAL mode, as Android does, but a checkpoint every 1,000 write-ahead log pages, against Android's 100. See Write-ahead log checkpoints.

The rest: thread-safe for one connection per thread (`SQLITE_THREADSAFE=2`, as Android's connection pool uses it), FTS3, FTS4, FTS5, R*Tree and JSON (built in since 3.38, so `SQLITE_ENABLE_JSON1` no longer changes anything), batch atomic writes where the file system supports them, no memory statistics, no expression depth limit, new files readable only by the app (0600), and no compile-option diagnostics.

What the move from requery's ndk-build to CMake needs, none of which changes SQLite:

- C++ without exceptions or RTTI, as ndk-build compiles by default and the NDK's CMake toolchain does not, and without sized deallocation. There is no C++ runtime (`ANDROID_STL=none`): requery's `JNIHelp.cpp` defines only the plain `operator new` and `delete`.
- On Linux and macOS the compiler runs without `CPATH`. flox points it at the desktop JDK's headers, which the compiler would search before the NDK's, and that JDK's `jni.h` lacks the `C_JNIEnv` that requery's `JNIHelp.h` uses.

## Write-ahead log checkpoints

In WAL mode, a checkpoint copies committed changes from the write-ahead log (the `-wal` file) into the database file. We keep requery's interval, which is also SQLite's default, so it differs from Android's on purpose:

| | This library | Android |
|---|---|---|
| `PRAGMA wal_autocheckpoint` | 1,000 pages | 100 pages (AOSP's `db_wal_autocheckpoint`; a phone maker can change it) |
| Log size that starts a checkpoint, with 4 KiB pages | about 4 MB | about 400 KB |

Query results and what a transaction guarantees are the same. What can differ:

- The `-wal` file can grow about ten times larger between checkpoints. On both, it is cut back to 512 KiB when the log is reset, and it can grow past the interval while a long read holds a checkpoint back.
- Checkpoints are rarer, but each can have more to copy, so the commit that triggers one can take longer.
- More recent commits can be in the `-wal` file only. A copy of the database that leaves the log out loses them: that is true on Android too, but it can lose more here.

To back up or copy a database:

- Copy its files only while nothing can write to it or checkpoint it, or the copy can be corrupt or miss commits. Close every connection, in every process, and keep them closed until the copy is finished. If a `-wal` file is still there (or a `-journal` file, when WAL is off), copy it too, under the copy's name plus the same suffix: after a crash it can hold what SQLite needs to recover the database. Before you reuse a copy's name, delete the older copy with its `-wal` and `-journal` files.
- If the database has to stay open, run `VACUUM INTO 'path'` with `execSQL`, outside a transaction and off the main thread. It writes a consistent copy, with the commits that are still in the log. The file must not exist yet; if the command is interrupted, delete what it wrote. While it runs:
  - Writes through the same `SQLiteDatabase` wait until it finishes. When WAL is off, reads through it wait too.
  - Another connection (a second `SQLiteDatabase`, or another process) can keep writing in WAL mode. When WAL is off, its writes wait, and fail with "database is locked" if the copy is still running when the connection's busy timeout ends (2.5 seconds by default). While a write waits, other connections' reads can wait or fail too.

`PRAGMA wal_checkpoint(TRUNCATE)` alone does not make an open database safe to copy: the next write starts a new log.

An app that wants Android's interval runs `PRAGMA wal_autocheckpoint=100` with `rawQuery` inside a transaction, and reads the row it returns. In WAL mode a `rawQuery` outside a transaction can run on a read connection, and the interval that counts is the one of the connection that commits. The setting is not stored in the file, so set it each time the database is opened. We have not measured the speed of the two intervals.

## Android's collations

`COLLATE LOCALIZED` and `COLLATE UNICODE` sort text as the phone's SQLite does (ADFA-7948):

| | Language | `'ana' = 'Ana'`, `'ana' = 'aná'` |
|---|---|---|
| `LOCALIZED` | the database's locale: the phone's when it was opened, or the one given to `setLocale` | equal |
| `UNICODE` | the process's default locale when the connection opened | different |

So a `UNIQUE` index on a `LOCALIZED` column takes only one of "Ana", "ana" and "aná", as on Android.

Android's SQLite calls ICU's C library, which apps can't use before Android 13. Ours calls `java.text.Collator`, which on Android is the same phone's ICU. The order can change with the Android version, as Android's own does; see the indexes after an Android update below.

Android's `LOCALIZED` uses only the language, country and variant of the locale, not its script or extensions: with the phone in Serbian (Latin) it sorts as for Serbian in Cyrillic. Ours does the same, so that both read the same index.

- **Existing `LOCALIZED` indexes.** Earlier builds of this library, and requery's, compare bytes. An index that one of them built is in the wrong order for this one, so a search that uses it can miss rows. Opening the database rebuilds these indexes only when the locale changed. Run `REINDEX LOCALIZED` once on such a database; ADFA-7949 will do it for you. If a `UNIQUE` index holds two values that are now equal, such as "Ana" and "ana", `REINDEX` fails with `UNIQUE constraint failed`. Remove the duplicates first. An index that the phone's SQLite built is already in the right order.
- **A `UNIQUE` `LOCALIZED` index and a new language.** Two values can differ in one language and be equal in another: "Åberg" and "Aberg" differ in Swedish and are equal in German. If an index holds both when the locale changes, the database no longer opens for writing, on Android and here. This library's message is "Failed to change locale for db". `SQLiteOpenHelper.getReadableDatabase` then opens it read-only without an error, and searches that use the index can miss rows. To recover, call `Locale.setDefault` with the old locale, open the database, remove the duplicates and close it, then set the new locale. If `setLocale` on an open database hits the same problem, it returns normally, and later calls fail.
- **`UNICODE` indexes and the default locale.** Nothing rebuilds a `UNICODE` index when the phone's language changes, on Android or here, so a search that uses the index can miss rows. After a change, close the database, open it again, then run `REINDEX UNICODE`. On a database that stayed open, `REINDEX` uses the old order.
- **Indexes after an Android update.** An update can change the sort order of a language. Nothing rebuilds the indexes then, on Android or here. Run `REINDEX LOCALIZED` and `REINDEX UNICODE` after one.
- **Connections that use another order than the index.** A database opened read-only is not rebuilt for a new language. A connection that stays open keeps its old order after another one has rebuilt the indexes for a new language. In both cases a search that uses the index can miss rows, and in the second a write can put a row in the wrong place, in a `UNICODE` index too. After a language change, close every connection before you open any, then open the database for writing first. If an old connection wrote after the change, also run `REINDEX LOCALIZED` and `REINDEX UNICODE`. Android has the same limits.
- **A default locale with a sort extension, on Android 9.** A language tag can ask for a special order, such as German phone book order (`de-DE-u-co-phonebk`). If an app on Android 9 makes such a locale its default before anything in the process has used a locale with an extension, a bug in that version's Java ICU ignores the special order, in `java.text.Collator` and so in our `UNICODE`. Android's own `UNICODE` uses it. Android 11 and 13 don't have the bug; Android 7 to 8.1 and 10 were not tested. `LOCALIZED` ignores extensions, so it is not affected.
- **Java errors.** SQLite gives a collation no way to report an error. If Java runs out of memory or stack during a comparison, the process stops, even if the app would catch the error, because a wrong answer could damage an index. This applies to a `SELECT` too. SQLite undoes the unfinished transaction the next time the database is opened.
- **Speed.** Each comparison is a call from C to Java, so it is slower than Android's. A sort of 100,000 rows took 14.5 s against 3.2 s on a Galaxy J7 with Android 9, and 2.0 s against 0.4 s on a Galaxy S20 FE with Android 13.

## Android's SQL functions

The phone's SQLite has SQL functions that Android adds and SQLite doesn't have (ADFA-7457). Code written for it can call them, so this library adds them too, with Android 11's behavior on every Android version:

- `PHONE_NUMBERS_EQUAL(a, b)`, `PHONE_NUMBERS_EQUAL(a, b, strict)` and `PHONE_NUMBERS_EQUAL(a, b, 0, min_match)` tell whether two phone numbers are the same number, as Android's contacts use them. The 4-argument form came with Android 11.
- `_PHONE_NUMBER_STRIPPED_REVERSED(number)` gives the number's dialable characters in reverse order.

So code that calls only these works here as it does on the phone's SQLite. The rest of what Android adds is not here:

- `PHONEBOOK`, a third collation, which AOSP's source says not to use. A query or index that names it fails.
- `upper()`, `lower()` and `LIKE` change or ignore case only for ASCII letters, and `REGEXP` has no implementation.
- `_DELETE_FILE(path)`, which Android's MediaProvider called from triggers, is left out on purpose: SQL stored in a database file from elsewhere, in a view, a trigger or a column's default, could delete the user's files with it.
- `_TOKENIZE`, which Android compiled out from Android 10, and `_LOG`, compiled out on every version.

## Other things Android's SQLite has and this one doesn't

- **`fts1` and `fts2` (ADFA-7905).** Android has only the FTS3 and FTS4 code, but AOSP's patch to SQLite also registers the names `fts1` and `fts2` for the FTS3 code. So `CREATE VIRTUAL TABLE t USING fts2(body)` works on the phone's SQLite and makes an FTS3 table. Here it fails with "no such module: fts2", and so does any read of such a table in a database the phone's SQLite made. The database's other tables still work. Write `fts3`, `fts4` or `fts5` instead. We leave the names out because adding them means patching the amalgamation again at every SQLite update. `SQLITE_ENABLE_FTS3_BACKWARDS`, which Android sets for this, does nothing without that patch.
- **`SQLiteDatabase.createRawStatement` and `SQLiteRawStatement` (ADFA-7905).** Android 15 added them: a prepared statement that the caller binds, steps and reads column by column. The requery classes don't have them. For a statement that returns no rows, or one value, use `compileStatement`; for rows, use `rawQuery` or `query`. In an app that turns on the SQLite debugger, the Gradle plugin fails the build at a call to `createRawStatement` and names it, even behind a check of the Android version.

The full-text search versions of each: Android's SQLite has FTS3 and FTS4, and this one has FTS3, FTS4 and FTS5. A database with an FTS5 table can't be searched with the phone's SQLite.

## Testing

The Android build compiles the library but can't run it: unit tests run on the desktop JVM, which can't load an Android `.so`. `test-sqlite-android.yml` runs `vendor.sh --check` on every pull request that changes this module. What the library does is checked on a phone: `BuildTest` in `src/androidTest` checks the SQLite version, each of the compile options above that adds or turns on something, requery's FTS, R*Tree, JSON and auto-vacuum options, a cursor that reads more rows than one window holds, that `sqlite_dbpage` is absent, and the 4096-byte pages of a new database. `AndroidFunctionsTest` runs AOSP's own phone-number test cases on this library and, on Android 9 and later, on the phone's SQLite (older Android has an older comparator), and checks that `_DELETE_FILE` is absent and that SQL's `load_extension()` stays off. `CollationsTest` compares both collations with the phone's SQLite for every pair of 73 names in ten locales, checks an index that the phone's SQLite built, and writes the time of a sort of 100,000 rows to the log (`adb logcat -s CollationsTest`). ADFA-7451's Steps to QA check that every database CoGo owns reports `sqlite_version()` 3.54.1 and the index databases `page_size` 4096.

To run the tests, build the test APK with `:subprojects:sqlite-android:assembleDebugAndroidTest`, then install it, run it and remove it with adb. Gradle's `connectedDebugAndroidTest` fails in this repository before any test runs (ADFA-5258; `docs/process/learnings.md`):

```bash
adb install -r -t build/outputs/apk/androidTest/debug/sqlite-android-debug-androidTest.apk
adb shell am instrument -w io.requery.android.sqlite.test/androidx.test.runner.AndroidJUnitRunner
adb uninstall io.requery.android.sqlite.test
```

`-t` is needed because a test APK is marked test-only. The test APK has androidx.sqlite 2.6.2, which needs Android 6.0, more than this module's minSdk 21. `src/androidTest/AndroidManifest.xml` lets the test APK build anyway, so run it on Android 6.0 or later, as every phone CoGo runs on is.

## Updating

`vendor.sh` rebuilds `upstream/` and requery's license notice from requery's release archive (`REQUERY_VERSION`) and the SQLite amalgamation zip (`SQLITE_VERSION`), each checked against its SHA-256, and any `patches/`. `vendor.sh --check` tells whether they match. To move to a new SQLite, change `SQLITE_VERSION`, `SQLITE_URL` and `SQLITE_SHA256` (sqlite.org's download page lists each zip's SHA3-256; check that too), run `vendor.sh`, and update the version in this README, in the module's description, in `BuildTest` and in the NOTICES of the templates that ship the AAR. To move to a new requery release, change `REQUERY_VERSION` and `REQUERY_SHA256`, and compare its `jni/sqlite/Android.mk` with `CMakeLists.txt`. To move to a newer AOSP, change `AOSP_COMMIT` and the SHA-256s in `AOSP_FILES`, run `vendor.sh`, and compare AOSP's `android/sqlite3_android.cpp` at the new commit with `cogo_android.cpp`. A template that ships the AAR lists AOSP's `external/sqlite` NOTICE (Apache-2.0) in its NOTICES alongside SQLite's and requery's.
