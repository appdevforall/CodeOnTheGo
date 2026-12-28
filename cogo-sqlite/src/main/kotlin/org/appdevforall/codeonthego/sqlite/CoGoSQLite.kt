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
 * No database file is open in both SQLite builds at the same time. Each build keeps its own record
 * of the process's POSIX locks on a file, so closing the file in one can silently drop the other's
 * lock. Opening a file with one build after the other has closed it is safe. A database that starts
 * over under ours, such as the symbol index, gets a new file name, and the file Android's SQLite
 * wrote is removed with [deleteAndroidSQLiteFile] first.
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
	 * which is stale now that the database starts over under a new name.
	 *
	 * @return whether the database file itself was deleted
	 */
	fun deleteAndroidSQLiteFile(
		context: Context,
		name: String,
	): Boolean = context.deleteDatabase(name)
}
