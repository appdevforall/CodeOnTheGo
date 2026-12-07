package org.appdevforall.codeonthego.sqlite

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CoGoSQLiteTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	@After
	fun tearDown() {
		context.deleteDatabase(NAME)
	}

	@Test
	fun `unit tests open through Android's SQLite, which Robolectric can load`() {
		assertThat(CoGoSQLite.openHelperFactory()).isInstanceOf(FrameworkSQLiteOpenHelperFactory::class.java)
	}

	@Test
	fun `deleting a file Android's SQLite wrote also deletes its log and shared memory`() {
		val db = context.getDatabasePath(NAME)
		db.parentFile!!.mkdirs()
		val files = listOf(db, File(db.path + "-wal"), File(db.path + "-shm"), File(db.path + "-journal"))
		files.forEach { it.writeText("x") }

		assertThat(CoGoSQLite.deleteAndroidSQLiteFile(context, NAME)).isTrue()
		files.forEach { assertWithMessage(it.name).that(it.exists()).isFalse() }
	}

	@Test
	fun `deleting a file that isn't there does nothing`() {
		assertThat(CoGoSQLite.deleteAndroidSQLiteFile(context, NAME)).isFalse()
	}

	private companion object {
		const val NAME = "cogo_sqlite_test.db"
	}
}
