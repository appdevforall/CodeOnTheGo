package org.appdevforall.codeonthego.utils

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import org.slf4j.LoggerFactory
import java.io.File

/**
 * A [DatabaseErrorHandler] that leaves the database's file in place (ADFA-7399).
 *
 * `SQLiteDatabase.openDatabase(path, factory, flags)` installs Android's `DefaultDatabaseErrorHandler`,
 * which closes the database and deletes its file when an open, a statement's execution or a cursor's
 * fill reports corruption (an open is then tried once more). None of the files the app opens this way
 * are the app's to delete on a failed read: documentation.db is written by the asset installers, in
 * place, so a read during a copy can see a page not yet written and report it as corruption; a debug
 * database on the sdcard is the developer's; and the recent-projects database that `WebServer`'s
 * /pr/pr debug page reads is Room's, holding the user's list, which a debug page must not delete. The
 * open or query still fails with the corruption error, and the caller reports it as before.
 */
object KeepFileOnCorruption : DatabaseErrorHandler {
	private val log = LoggerFactory.getLogger(KeepFileOnCorruption::class.java)

	override fun onCorruption(dbObj: SQLiteDatabase) {
		log.warn("SQLite reported corruption in '{}'; leaving the file in place", dbObj.path)
	}
}

/**
 * Opens [path] as `SQLiteDatabase.openDatabase(path, null, flags)` does, but a corruption error
 * leaves the file in place: see [KeepFileOnCorruption].
 *
 * @param flags For a read-write open of a file the app doesn't own, include `NO_LOCALIZED_COLLATORS`:
 * without it, Android adds its `android_metadata` table to the file.
 * @param journalMode The journal mode for a read-write open. Without one, Android 9 opens it in
 * compatibility WAL, which switches a rollback-journal file to WAL by rewriting its header.
 */
fun openDatabaseKeepingFile(
	path: String,
	flags: Int,
	journalMode: String? = null,
): SQLiteDatabase {
	if (journalMode == null) return SQLiteDatabase.openDatabase(path, null, flags, KeepFileOnCorruption)
	val params =
		SQLiteDatabase.OpenParams
			.Builder()
			.setOpenFlags(flags)
			.setErrorHandler(KeepFileOnCorruption)
			.setJournalMode(journalMode)
			.build()
	return SQLiteDatabase.openDatabase(File(path), params)
}
