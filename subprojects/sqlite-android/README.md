# sqlite-android

requery's [sqlite-android](https://github.com/requery/sqlite-android), built here on SQLite 3.54.1 (ADFA-7451). It is an SQLite for Android apps that is not the phone's own: the `io.requery.android.database` classes, Android's `SQLiteDatabase` API, and `RequerySQLiteOpenHelperFactory` for Room and other `SupportSQLiteOpenHelper` users, over `libsqlite3x.so`. Apps built with Code on the Go use it: the JavaScript-in-SQLite template, because sqlite-js is an extension that the phone's SQLite won't load, and the SQLite debugger, which runs inside `libsqlite3x.so`.

requery's latest release, 3.49.0, ships SQLite 3.49.0, and requery has released no newer SQLite. So this module builds requery's 3.49.0 sources on a newer SQLite amalgamation, and from now on we update SQLite ourselves, including for security releases.

`createSqliteAndroidAar` writes `build/libs/sqlite-android.aar`. The manual `release-sqlite-android.yml` workflow builds it from `main` and publishes it to the moving `sqlite-android-latest` release, from which dev-assets fetches it into the templates.

## Contents

- `upstream/requery/`: requery's sqlite-android 3.49.0 release (Apache-2.0): its `LICENSE`, the Java sources, the JNI glue in `jni/sqlite/`, the manifest and the keep rules. Only those files. requery's unreleased master (`0bbaa7a8b`, SQLite 3.50.4) differs from 3.49.0 only in build files and the SQLite version, so this is the same Java and JNI code.
- `upstream/aosp/`: three files from AOSP's `external/sqlite` (Apache-2.0) at commit `38878b88`, the one `AOSP_COMMIT` names: Android's phone-number comparison (`PhoneNumberUtils.cpp`, `PhoneNumberUtils.h`, `OldPhoneNumberUtils.cpp`). Its `NOTICE` goes to `META-INF`. See Android's SQL functions.
- `upstream/sqlite/`: `sqlite3.c`, `sqlite3.h` and `sqlite3ext.h` from the SQLite 3.54.1 amalgamation. SQLite is in the public domain.
- `patches/`: our changes to requery's files, which `vendor.sh` applies in order. `0001-default-page-size-4096.patch` makes new databases use 4096-byte pages instead of 1024; see Page size. `0002-register-android-functions.patch` turns on, in requery's `nativeOpen`, the call that registers Android's own SQL functions on each connection, which requery left disabled, and points it at ours. `0003-load-extension-c-api-only.patch` makes loading an extension from Java (`customExtensions`) turn on only SQLite's C function for it, not also the SQL function `load_extension()`, which in requery stayed on afterwards and let any SQL run on that database load native code. `0004-statement-hook.patch` adds `SQLiteStatementHook`; see Statement hook. `0005-log-listener.patch` has requery's log function ask `cogo_log.c` first; see Log listener.
- `patches/sqlite/`: our changes to SQLite's own files, applied the same way. `0001-parse-tree.patch` adds `cogo_sqlite3_parse_tree`; see Parse tree. `0002-parameter-columns.patch` adds `cogo_sqlite3_parameter_columns`; see Parameter columns.
- `src/main/cpp/cogo_android.cpp`: Android's own SQL functions, ported from AOSP's `sqlite3_android.cpp`. See Android's SQL functions.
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
- More recent commits can be in the `-wal` file only. Code that copies a database must copy the `-wal` file with it, or run `PRAGMA wal_checkpoint(TRUNCATE)` first and check that it was not busy. That is true on Android too, but a copy that leaves the log out can lose more here.

An app that wants Android's interval runs `PRAGMA wal_autocheckpoint=100` with `rawQuery` inside a transaction, and reads the row it returns. In WAL mode a `rawQuery` outside a transaction can run on a read connection, and the interval that counts is the one of the connection that commits. The setting is not stored in the file, so set it each time the database is opened. We have not measured the speed of the two intervals.

## Android's SQL functions

The phone's SQLite has SQL functions that Android adds and SQLite doesn't have (ADFA-7457). Code written for it can call them, so this library adds them too, with Android 11's behavior on every Android version:

- `PHONE_NUMBERS_EQUAL(a, b)`, `PHONE_NUMBERS_EQUAL(a, b, strict)` and `PHONE_NUMBERS_EQUAL(a, b, 0, min_match)` tell whether two phone numbers are the same number, as Android's contacts use them. The 4-argument form came with Android 11.
- `_PHONE_NUMBER_STRIPPED_REVERSED(number)` gives the number's dialable characters in reverse order.

So code that calls only these works here as it does on the phone's SQLite. The rest of what Android adds is not here:

- `LOCALIZED` exists, but compares bytes instead of sorting by the phone's language. `UNICODE` and `PHONEBOOK` don't exist, so a query or index that names one fails.
- There is no ICU: `upper()`, `lower()` and `LIKE` change or ignore case only for ASCII letters, and `REGEXP` has no implementation.
- `_DELETE_FILE(path)`, which Android's MediaProvider called from triggers, is left out on purpose: SQL stored in a database file from elsewhere, in a view, a trigger or a column's default, could delete the user's files with it.
- `_TOKENIZE`, which Android compiled out from Android 10, and `_LOG`, compiled out on every version.

## Parse tree

`cogo_sqlite3_parse_tree(db, sql, max_bytes, &rc)` (ADFA-7867) compiles one statement, does not run it, and returns SQLite's parse tree of it as text, to free with `sqlite3_free`. It is for the SQLite debugger. Nothing in the library calls it, and there is no Java method for it. `SELECT bar FROM foo WHERE baz > ?` gives:

```
'-- SELECT (1/7A2C40) selFlags=0x0 nSelectRow=0
    |-- result-set
    |   '-- SPAN("bar") 
    |       '-- ID "bar"
    |-- FROM
    |   '-- {-1:*} foo
    '-- WHERE
        '-- GT
            |-- ID "baz"
            '-- VARIABLE(?,1)
```

The text comes from SQLite's own printer, which it otherwise compiles only with `SQLITE_DEBUG`, a build that was 1.8 to 2.9 times slower in a host test. The patch compiles the printer alone, under `COGO_PARSE_TREE`, and sends its text to the caller instead of standard output. Without `COGO_PARSE_TREE`, SQLite compiles as before.

- It prints a SELECT, INSERT, UPDATE or DELETE as written, before SQLite looks names up, expands `*` or rewrites anything. The SELECT of a CREATE TABLE ... AS is printed after its names are looked up. Other statements have no tree.
- A RETURNING clause and the triggers a statement fires are not in it.
- A PRAGMA is not even compiled, because SQLite carries out some of them while it compiles them.
- A tree over 200 levels fails with `SQLITE_TOOBIG`: the printer calls itself for each level, and this build has no limit on the depth of an expression, so a chain of thousands of ORs would use up a thread's stack.
- The text is for people and models to read. Its format can change with any SQLite version, and it holds memory addresses, so do not parse it or compare two of them.
- One tree is printed at a time in a process, under SQLite's main mutex. An app that never asks for one pays a NULL check for each statement compiled: no difference showed in a host test of 20,000 prepares. It adds 32 KB to `libsqlite3x.so` on arm64-v8a and 36 KB on armeabi-v7a, or 15 and 17 KB compressed.

## Parameter columns

`cogo_sqlite3_parameter_columns(db, sql, bytes, callback, context)` (ADFA-7872) compiles one statement (UTF-16), does not run it, and calls back with the table and column that each bound parameter goes with. The database debugger shows them beside the values of a paused statement. Nothing in the library calls it, and there is no Java method for it. For `UPDATE foo SET baz = ? WHERE id = ? AND lower(bar) = ?` it reports `foo.baz` and `foo.id`, and nothing for the third.

- A parameter goes with a column if it is stored in it, by INSERT, UPDATE or an upsert, or compared with it, by `=`, `<` and the like, IS, IN, BETWEEN, LIKE, GLOB, MATCH or REGEXP, also as the first argument of `nullif()` or inside `ifnull()`, `coalesce()`, a CAST or a COLLATE. Any other expression around it, such as `? + 1`, leaves it without one.
- The rowid goes by its INTEGER PRIMARY KEY's name, or `rowid` without one. The table is NULL for a column of a subquery or a WITH name.
- Not reported: a parameter in a table function's arguments, after a `*` in the SELECT of an INSERT, or in `CASE column WHEN ?`.
- A PRAGMA is not compiled, as for the parse tree.
- `cogo_sqlite3_set_changes(db, n)` is in the same patch: it makes `changes()` n again. The database debugger runs EXPLAIN QUERY PLAN on the app's connection, which for an INSERT, UPDATE or DELETE sets it to 0, and the paused statement can depend on it, as `INSERT ... WHERE changes() = 0` does.
- It is compiled under `COGO_PARAMETER_COLUMNS`, and adds 3.5 KB to `libsqlite3x.so`. An app that never asks pays a few NULL checks for each statement compiled.

## Statement hook

`SQLiteStatementHook.install(hook)` (ADFA-7872) has `hook.beforeStatement(databasePath, sql, bindArgs, sqlite3)` called on the app's thread before each statement the app runs. It is for the database debugger's breakpoints: the hook pauses the app by not returning. Nothing in the library installs one, and without one a statement costs one extra read of a field.

- `SQLiteSession` calls it, not `SQLiteConnection`, whose methods also run a connection's setup PRAGMAs while the connection pool's lock is held: a pause there would stop every thread that uses the database.
- `sqlite3` is that connection's `sqlite3*`, so the debugger can ask SQLite which tables the statement uses.
- The statement has its connection by then, so another statement that needs that connection waits in the pool, without SQLite's 2.5 s limit on waiting for a lock.
- The BEGIN, COMMIT and ROLLBACK of `beginTransaction` and `endTransaction` are seen too. A query is seen at each window read from its first row, so once, unless the app moves its cursor back past a window.
- An exception the hook throws goes to the app in place of running the statement. For a COMMIT or ROLLBACK the session then rolls SQLite's transaction back itself, since it has already dropped its own record of it: left open, it would make the connection's next `beginTransaction` fail.
- For any other statement, `hook.rollsBackTransaction(thrown)` says whether SQLite would have rolled the whole transaction back with that error. If so the session does it before the app gets the exception. The app is then where the real error leaves it: its later statements are saved one by one, and ending the transaction fails with "no transaction is active".
- `hook.afterStatement(databasePath, sql, sqlite3, resultKind, result, thrown)` is called when the statement has ended, before the app gets its result or exception and while the statement still has its connection. For a query that is after its first window, which counts all of its rows. `result` is the changed rows, the new rowid, the number of rows or the number asked for, as `resultKind` says; a cursor that goes back to its start gives none. What it throws goes to the app instead. That undoes nothing the statement did, except that `rollsBackTransaction` is asked as above, and that after a BEGIN, COMMIT or ROLLBACK a transaction that is still open is rolled back.
- `hook.statementNotCompiled(databasePath, sql, sqlite3, thrown)` is called when SQLite cannot compile a statement, as when its table does not exist. requery compiles each statement before the app can run it, so `beforeStatement` is not called for such a one. What it throws goes to the app instead, and `rollsBackTransaction` is asked as above.
- The hook returns the values to run the statement with: the app's own, or others in a new array of the same length. A compiled statement keeps the app's for its next run. A query's go into its own array, because requery runs it again for each window of rows: with the app's values there, later rows would come from another query. So a cursor keeps them until it is closed or gets new selection arguments.
- A statement run through the C API is not seen: one inside a trigger, a custom function or an extension.

## Log listener

`cogo_sqlite3_log_to(fn)` (`src/main/cpp/cogo_log.h`, ADFA-7872) has `fn` called with each message SQLite writes to its log, before requery's log function gets it. If `fn` returns nonzero, the message is not logged. SQLite itself takes only one log function, and only before its first use, when the database debugger is not loaded yet. The debugger uses it to show a statement's messages, and to keep those about its own work out of the app's log. `fn` is called on the thread that the message is from and must not use SQLite. Nothing in the library sets one, and then every message is logged as before.

## Other things Android's SQLite has and this one doesn't

- **`fts1` and `fts2` (ADFA-7905).** Android has only the FTS3 and FTS4 code, but AOSP's patch to SQLite also registers the names `fts1` and `fts2` for the FTS3 code. So `CREATE VIRTUAL TABLE t USING fts2(body)` works on the phone's SQLite and makes an FTS3 table. Here it fails with "no such module: fts2", and so does any read of such a table in a database the phone's SQLite made. The database's other tables still work. Write `fts3`, `fts4` or `fts5` instead. We leave the names out because adding them means patching the amalgamation again at every SQLite update. `SQLITE_ENABLE_FTS3_BACKWARDS`, which Android sets for this, does nothing without that patch.
- **`SQLiteDatabase.createRawStatement` and `SQLiteRawStatement` (ADFA-7905).** Android 15 added them: a prepared statement that the caller binds, steps and reads column by column. The requery classes don't have them. For a statement that returns no rows, or one value, use `compileStatement`; for rows, use `rawQuery` or `query`. In an app that turns on the SQLite debugger, the Gradle plugin fails the build at a call to `createRawStatement` and names it, even behind a check of the Android version.

The full-text search versions of each: Android's SQLite has FTS3 and FTS4, and this one has FTS3, FTS4 and FTS5. A database with an FTS5 table can't be searched with the phone's SQLite.

## Testing

`test.sh` tests the parse tree and the parameter columns on a host (gcc), with SQLite built with the options in `CMakeLists.txt`, under AddressSanitizer, UBSan and ThreadSanitizer. `test-sqlite-android.yml` runs it. The rest needs a phone.

The Android build compiles the library but can't run it: unit tests run on the desktop JVM, which can't load an Android `.so`. `test-sqlite-android.yml` runs `vendor.sh --check` on every pull request that changes this module. What the library does is checked on a phone: `BuildTest` in `src/androidTest` checks the SQLite version, each of the compile options above that adds or turns on something, requery's FTS, R*Tree, JSON and auto-vacuum options, a cursor that reads more rows than one window holds, that `sqlite_dbpage` is absent, and the 4096-byte pages of a new database. `AndroidFunctionsTest` runs AOSP's own phone-number test cases on this library and, on Android 9 and later, on the phone's SQLite (older Android has an older comparator), and checks that `_DELETE_FILE` is absent and that SQL's `load_extension()` stays off. `StatementHookTest` checks what the statement hook sees, that a second writer waits for a paused one, and that an exception in place of a COMMIT leaves no transaction open, or rolls one back when the hook asks, what each kind of statement gives the hook after it ran and what an exception there leaves behind, that a statement that does not compile is seen, and that other values from the hook are used for one run of a statement and every window of a query. ADFA-7451's Steps to QA check that every database CoGo owns reports `sqlite_version()` 3.54.1 and the index databases `page_size` 4096.

To run the tests, build the test APK with `:subprojects:sqlite-android:assembleDebugAndroidTest`, then install it, run it and remove it with adb. Gradle's `connectedDebugAndroidTest` fails in this repository before any test runs (ADFA-5258; `docs/process/learnings.md`):

```bash
adb install -r -t build/outputs/apk/androidTest/debug/sqlite-android-debug-androidTest.apk
adb shell am instrument -w io.requery.android.sqlite.test/androidx.test.runner.AndroidJUnitRunner
adb uninstall io.requery.android.sqlite.test
```

`-t` is needed because a test APK is marked test-only. The test APK has androidx.sqlite 2.6.2, which needs Android 6.0, more than this module's minSdk 21. `src/androidTest/AndroidManifest.xml` lets the test APK build anyway, so run it on Android 6.0 or later, as every phone CoGo runs on is.

## Updating

`vendor.sh` rebuilds `upstream/` and requery's license notice from requery's release archive (`REQUERY_VERSION`) and the SQLite amalgamation zip (`SQLITE_VERSION`), each checked against its SHA-256, and any `patches/`. `vendor.sh --check` tells whether they match. To move to a new SQLite, change `SQLITE_VERSION`, `SQLITE_URL` and `SQLITE_SHA256` (sqlite.org's download page lists each zip's SHA3-256; check that too), run `vendor.sh` (when `patches/sqlite/` no longer applies, redo the patch by hand on the new `sqlite3.c`) and `test.sh`, and update the version in this README, in the module's description, in `BuildTest` and in the NOTICES of the templates that ship the AAR. To move to a new requery release, change `REQUERY_VERSION` and `REQUERY_SHA256`, and compare its `jni/sqlite/Android.mk` with `CMakeLists.txt`. To move to a newer AOSP, change `AOSP_COMMIT` and the SHA-256s in `AOSP_FILES`, run `vendor.sh`, and compare AOSP's `android/sqlite3_android.cpp` at the new commit with `cogo_android.cpp`. A template that ships the AAR lists AOSP's `external/sqlite` NOTICE (Apache-2.0) in its NOTICES alongside SQLite's and requery's.
