package com.itsaky.androidide.utils

import android.database.DefaultDatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
class KeepFileOnCorruptionTest {
	@get:Rule
	val folder = TemporaryFolder()

	// Android's default handler deletes the file; this one is passed wherever the app opens a file
	// it does not own (ADFA-7399). The default's deletion is the control: it shows the check can fail.
	@Test
	fun `the handler leaves the file in place, where Android's default deletes it`() {
		val kept = database("kept.db")
		val deleted = database("deleted.db")

		openDatabaseKeepingFile(kept.absolutePath, SQLiteDatabase.OPEN_READONLY).use { KeepFileOnCorruption.onCorruption(it) }
		// Not in use {}: the default handler closes the database itself.
		DefaultDatabaseErrorHandler().onCorruption(
			SQLiteDatabase.openDatabase(deleted.absolutePath, null, SQLiteDatabase.OPEN_READONLY),
		)

		assertThat(kept.exists()).isTrue()
		assertThat(deleted.exists()).isFalse()
	}

	// A read of documentation.db while an installer rewrites it in place can reach pages not yet
	// written. The read fails, and the file stays for the installer to finish. The corruption
	// exception is the one SQLiteQuery hands to the error handler.
	@Test
	fun `a read of a damaged file fails and leaves the file in place`() {
		val file = database("documentation.db")
		zeroPagesAfterTheSecond(file)

		openDatabaseKeepingFile(file.absolutePath, SQLiteDatabase.OPEN_READONLY).use { database ->
			assertThrows(SQLiteDatabaseCorruptException::class.java) { readAll(database) }
		}

		assertThat(file.exists()).isTrue()
	}

	// The control for the test above: the same read of the same damaged file, opened as the app
	// opened it before, deletes the file. So that read does reach the error handler.
	@Test
	fun `the same read through Android's default handler deletes the file`() {
		val file = database("documentation.db")
		zeroPagesAfterTheSecond(file)

		// Not in use {}: the default handler closes the database itself.
		val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
		assertThrows(SQLiteDatabaseCorruptException::class.java) { readAll(database) }

		assertThat(file.exists()).isFalse()
	}

	// An open with a journal mode, as the plugin manager's is, goes through OpenParams. SQLite may
	// report the damage while the open reads the schema, so the open and the read are both asserted.
	@Test
	fun `a read-write open with a journal mode of a damaged file fails and leaves the file in place`() {
		val file = database("documentation.db")
		zeroPagesAfterTheSecond(file)
		val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS

		assertThrows(SQLiteDatabaseCorruptException::class.java) {
			openDatabaseKeepingFile(file.absolutePath, flags, journalMode = "TRUNCATE").use { readAll(it) }
		}

		assertThat(file.exists()).isTrue()
	}

	private fun readAll(database: SQLiteDatabase) {
		database.rawQuery("SELECT sum(length(data)) FROM t", null).use { it.moveToFirst() }
	}

	/**
	 * A database whose table `t` spans many pages: 50 rows of 4,000 random bytes. It keeps a rollback
	 * journal, as documentation.db does; Android's own open would switch it to WAL on Android 9.
	 */
	private fun database(name: String): File {
		val file = File(folder.root, name)
		val params =
			SQLiteDatabase.OpenParams
				.Builder()
				.setOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY)
				.setJournalMode("DELETE")
				.build()
		SQLiteDatabase.openDatabase(file, params).use { db ->
			db.execSQL("CREATE TABLE t (data BLOB)")
			repeat(50) { db.execSQL("INSERT INTO t VALUES (randomblob(4000))") }
		}
		return file
	}

	private fun zeroPagesAfterTheSecond(file: File) {
		RandomAccessFile(file, "rw").use { raf ->
			raf.seek(16)
			val pageSize = raf.readUnsignedShort().let { if (it == 1) 65_536 else it }
			val from = 2L * pageSize
			raf.seek(from)
			raf.write(ByteArray((raf.length() - from).toInt()))
		}
	}
}
