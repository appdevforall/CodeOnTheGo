package org.appdevforall.codeonthego.plugins.manager.documentation

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** documentation.db's write connection turns secure delete off (ADFA-7465); other connections keep the default. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PluginDocumentationSecureDeleteTest {
	private val context = RuntimeEnvironment.getApplication()
	private val manager = PluginDocumentationManager(context)
	private val dbFile = context.getDatabasePath("documentation.db")

	@Before
	fun setUp() {
		dbFile.parentFile?.mkdirs()
		SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { it.execSQL("CREATE TABLE t (x TEXT)") }
	}

	@After
	fun tearDown() {
		dbFile.delete()
	}

	private fun secureDelete(db: SQLiteDatabase): Long = db.compileStatement("PRAGMA secure_delete").use { it.simpleQueryForLong() }

	@Test
	fun `disableSecureDelete turns it off on a connection that had it on`() {
		SQLiteDatabase.create(null).use { db ->
			db.compileStatement("PRAGMA secure_delete = ON").use { it.simpleQueryForLong() }
			assertEquals(1L, secureDelete(db))

			manager.disableSecureDelete(db)

			assertEquals(0L, secureDelete(db))
		}
	}

	@Test
	fun `getPluginDatabase returns a connection with secure_delete off`() {
		val db = runBlocking { manager.getPluginDatabase() }
		assertNotNull(db)
		db!!.use { assertEquals(0L, secureDelete(it)) }
	}

	@Test
	fun `a read-only connection on the same file is not changed`() {
		val writer = runBlocking { manager.getPluginDatabase() }!!
		val reader = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
		try {
			assertEquals(0L, secureDelete(writer))
			assertEquals(1L, secureDelete(reader))
		} finally {
			reader.close()
			writer.close()
		}
	}
}
