package org.appdevforall.sqliteandroid;

import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory;
import io.requery.android.database.sqlite.SQLiteCustomExtension;
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration;

/**
 * Turns on Android's {@code _DELETE_FILE(path)} SQL function for a database (ADFA-7457). It is off by default because one SQL statement can then delete files.
 *
 * <p>
 * {@code _DELETE_FILE(path)} deletes the file at {@code path}, as Android's own SQLite does: Android's MediaProvider called it from triggers, so that deleting a row also deleted its file. It deletes only a path under the phone's shared storage (the {@code EXTERNAL_STORAGE} or {@code SECONDARY_STORAGE} paths, such as {@code /sdcard/...}), and refuses any path that contains {@code /../} or ends in {@code /..}. Its path check is stricter than Android's (see the module's README). It returns 1 if it deleted the file, 0 if the delete failed, and NULL if it refused the path.
 *
 * <p>
 * Use it with caution: like Android's, it works in triggers and views, so a database's triggers, including those in a database file from elsewhere, can delete files in shared storage.
 *
 * <p>
 * With {@link RequerySQLiteOpenHelperFactory}, or Room through it:
 *
 * <pre>{@code
 * new RequerySQLiteOpenHelperFactory(Collections.singletonList(DeleteFileFunction.enable()))
 * }</pre>
 *
 * <p>
 * With a {@link SQLiteDatabaseConfiguration} of your own, add {@link #EXTENSION} to its {@code customExtensions}.
 */
public final class DeleteFileFunction {
	/** The entry point in this library's own libsqlite3x.so that registers the function. */
	public static final SQLiteCustomExtension EXTENSION = new SQLiteCustomExtension("libsqlite3x.so",
			"cogo_delete_file_init");

	/** The option that turns the function on for every database the factory opens. */
	public static RequerySQLiteOpenHelperFactory.ConfigurationOptions enable() {
		return new RequerySQLiteOpenHelperFactory.ConfigurationOptions() {
			@Override
			public SQLiteDatabaseConfiguration apply(SQLiteDatabaseConfiguration configuration) {
				configuration.customExtensions.add(EXTENSION);
				return configuration;
			}
		};
	}

	private DeleteFileFunction() {}
}
