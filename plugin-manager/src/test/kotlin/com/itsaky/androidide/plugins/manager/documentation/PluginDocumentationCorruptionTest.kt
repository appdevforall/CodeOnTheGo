package com.itsaky.androidide.plugins.manager.documentation

import android.database.sqlite.SQLiteDatabase
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * The plugin manager's read of documentation.db that hits SQLite's corruption error, as one during
 * an installer's rewrite of the file in place can, fails without deleting the file (ADFA-7399).
 * Android's default error handler would delete it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PluginDocumentationCorruptionTest {
	@Test
	fun `a check of a damaged documentation database leaves the file in place`() {
		val context = RuntimeEnvironment.getApplication()
		val file = context.getDatabasePath("documentation.db").apply { parentFile?.mkdirs() }
		// The check scans TooltipCategories, one row a page.
		SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
			db.execSQL("CREATE TABLE TooltipCategories (id INTEGER PRIMARY KEY, category TEXT)")
			repeat(50) { db.execSQL("INSERT INTO TooltipCategories (category) VALUES (hex(randomblob(2000)))") }
		}
		zeroPagesAfterTheSecond(file)

		val installed = runBlocking { PluginDocumentationManager(context).isPluginDocumentationInstalled("example") }

		assertThat(installed).isFalse()
		assertThat(file.exists()).isTrue()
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
