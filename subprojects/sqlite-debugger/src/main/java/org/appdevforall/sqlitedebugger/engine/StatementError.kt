package org.appdevforall.sqlitedebugger.engine

import android.database.sqlite.SQLiteAbortException
import android.database.sqlite.SQLiteAccessPermException
import android.database.sqlite.SQLiteBindOrColumnIndexOutOfRangeException
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDatatypeMismatchException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteMisuseException
import android.database.sqlite.SQLiteOutOfMemoryException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import android.database.sqlite.SQLiteTableLockedException

/**
 * The errors a paused statement can be made to fail with: SQLite's result code and text, and the exception requery's
 * `android_database_SQLiteCommon.cpp` throws for that code.
 *
 * Corruption (`SQLITE_CORRUPT`, `SQLITE_NOTADB`) is left out on purpose: Android's default handler answers it by
 * deleting the database.
 */
enum class StatementError(
	val code: Int,
	val text: String,
	private val create: (String) -> SQLiteException,
) {
	ERROR(1, "SQL logic error", ::SQLiteException),
	PERM(3, "access permission denied", ::SQLiteAccessPermException),
	ABORT(4, "query aborted", ::SQLiteAbortException),
	BUSY(5, "database is locked", ::SQLiteDatabaseLockedException),
	LOCKED(6, "database table is locked", ::SQLiteTableLockedException),
	NOMEM(7, "out of memory", ::SQLiteOutOfMemoryException),
	READONLY(8, "attempt to write a readonly database", ::SQLiteReadOnlyDatabaseException),
	IOERR(10, "disk I/O error", ::SQLiteDiskIOException),
	FULL(13, "database or disk is full", ::SQLiteFullException),
	CANTOPEN(14, "unable to open database file", ::SQLiteCantOpenDatabaseException),
	TOOBIG(18, "string or blob too big", ::SQLiteBlobTooBigException),
	CONSTRAINT(19, "constraint failed", ::SQLiteConstraintException),
	MISMATCH(20, "datatype mismatch", ::SQLiteDatatypeMismatchException),
	MISUSE(21, "bad parameter or other API misuse", ::SQLiteMisuseException),
	RANGE(25, "column index out of range", ::SQLiteBindOrColumnIndexOutOfRangeException),
	CONSTRAINT_CHECK(275, "CHECK constraint failed", ::SQLiteConstraintException),
	CONSTRAINT_FOREIGNKEY(787, "FOREIGN KEY constraint failed", ::SQLiteConstraintException),
	CONSTRAINT_NOTNULL(1299, "NOT NULL constraint failed", ::SQLiteConstraintException),
	CONSTRAINT_PRIMARYKEY(1555, "UNIQUE constraint failed", ::SQLiteConstraintException),
	CONSTRAINT_UNIQUE(2067, "UNIQUE constraint failed", ::SQLiteConstraintException),
	;

	/** Worded as requery words SQLite's own. Create it on the thread that throws it, whose stack trace it takes. */
	fun exception(text: String = this.text): SQLiteException = create("$text (code $code)")

	companion object {
		/** What requery throws for SQLite's [code], which can be an extended one, with its text [message]. */
		fun exception(
			code: Int,
			message: String,
		): SQLiteException =
			(
				entries.find {
					it.code == code
				} ?: entries.find { it.code == code and 0xff } ?: ERROR
			).create("$message (code $code)")

		/**
		 * Whether SQLite rolls the open transaction back with this error (`sqlite3VdbeHalt`). For `full` and `nomem` it
		 * undoes only the statement if that keeps a statement journal, as some that change several rows do; here it is
		 * always the transaction, the usual case.
		 */
		fun rollsBackTransaction(thrown: Throwable): Boolean =
			thrown is SQLiteDiskIOException || thrown is SQLiteFullException || thrown is SQLiteOutOfMemoryException
	}
}
