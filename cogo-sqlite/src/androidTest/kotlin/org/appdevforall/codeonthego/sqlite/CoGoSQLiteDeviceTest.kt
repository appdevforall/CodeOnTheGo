package org.appdevforall.codeonthego.sqlite

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** On a phone, CoGo's databases open through our SQLite, not the phone's (ADFA-7451). */
@RunWith(AndroidJUnit4::class)
class CoGoSQLiteDeviceTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	@After
	fun tearDown() {
		context.deleteDatabase(NAME)
	}

	@Test
	fun theFactoryIsRequerys() {
		assertTrue(CoGoSQLite.openHelperFactory() is RequerySQLiteOpenHelperFactory)
	}

	@Test
	fun aDatabaseOpenedThroughItRunsOurSQLiteWith4096BytePages() {
		val helper =
			CoGoSQLite.openHelperFactory().create(
				SupportSQLiteOpenHelper.Configuration
					.builder(context)
					.name(NAME)
					.callback(
						object : SupportSQLiteOpenHelper.Callback(1) {
							override fun onCreate(db: SupportSQLiteDatabase) {
								db.execSQL("CREATE TABLE t (x)")
							}

							override fun onUpgrade(
								db: SupportSQLiteDatabase,
								oldVersion: Int,
								newVersion: Int,
							) {}
						},
					).build(),
			)
		helper.use {
			val db = it.writableDatabase
			assertEquals("3.54.1", db.string("SELECT sqlite_version()"))
			assertEquals("4096", db.string("PRAGMA page_size"))
		}
	}

	private fun SupportSQLiteDatabase.string(sql: String): String =
		query(sql).use { c ->
			c.moveToFirst()
			c.getString(0)
		}

	private companion object {
		const val NAME = "cogo_sqlite_device_test.db"
	}
}
