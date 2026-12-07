package org.appdevforall.codeonthego.sqlite

import android.content.Context
import android.os.Build
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory

/**
 * The SQLite that CoGo's own databases use (ADFA-7451): `:subprojects:sqlite-android`, requery's
 * sqlite-android on a newer SQLite than the phone's, so every phone runs the same SQLite.
 *
 * No database file is ever opened by two SQLite builds: their file locks don't see each other, so
 * both could write it at once. A database moving here gets a new file name, and the file Android's
 * SQLite wrote is removed with [deleteAndroidSQLiteFile] before the new one is opened.
 */
object CoGoSQLite {
	/**
	 * Robolectric runs on the desktop JVM, which can't load requery's Android library, so unit
	 * tests open through Android's SQLite instead; on a phone this is always requery. Robolectric
	 * sets [Build.FINGERPRINT] to "robolectric".
	 */
	private val underRobolectric = Build.FINGERPRINT == "robolectric"

	/** The factory every CoGo database opens through. */
	fun openHelperFactory(): SupportSQLiteOpenHelper.Factory =
		if (underRobolectric) FrameworkSQLiteOpenHelperFactory() else RequerySQLiteOpenHelperFactory()

	/**
	 * Deletes the database [name] in [context]'s database directory, with its journal, WAL and
	 * shared-memory files, if they exist. For a file an earlier CoGo wrote with Android's SQLite,
	 * which must not be opened again now that its contents live under a new name.
	 *
	 * @return whether the database file itself was deleted
	 */
	fun deleteAndroidSQLiteFile(
		context: Context,
		name: String,
	): Boolean = context.deleteDatabase(name)
}
