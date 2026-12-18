package org.appdevforall.codeonthego.idetooltips

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * A tooltip read that hits SQLite's corruption error, as one during an installer's rewrite of
 * documentation.db in place can, fails without deleting the file (ADFA-7399). Android's default
 * error handler would delete it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class TooltipDatabaseCorruptionTest {
	@get:Rule
	val folder = TemporaryFolder()

	// A global the test sets: put back for the tests that run after it.
	private val docDbBefore: File? = Environment.DOC_DB

	@After
	fun restoreDocDb() {
		Environment.DOC_DB = docDbBefore
	}

	@Test
	fun `a tooltip read from a damaged documentation database leaves the file in place`() {
		val file = File(folder.root, "documentation.db")
		// LastChange is the first table the read scans (DatabaseVersionResolver), one row a page.
		SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
			db.execSQL("CREATE TABLE LastChange (changeTime TEXT, documentationSet TEXT, who TEXT)")
			repeat(50) { db.execSQL("INSERT INTO LastChange VALUES ('2026-12-01', 'other', hex(randomblob(2000)))") }
		}
		zeroPagesAfterTheSecond(file)
		Environment.DOC_DB = file

		val tooltip = runBlocking { TooltipManager.getTooltip(RuntimeEnvironment.getApplication(), "ide", "editor") }

		assertNull(tooltip)
		assertTrue("documentation.db was deleted", file.exists())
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
