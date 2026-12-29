package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class StatementErrorTest {
	private val jni = File("../sqlite-android/upstream/requery/sqlite-android/src/main/jni/sqlite")

	@Test
	fun onlyTheErrorsSqliteRollsBackForRollBack() {
		val rolledBack = StatementError.entries.filter { StatementError.rollsBackTransaction(it.exception()) }

		assertThat(rolledBack).containsExactly(StatementError.NOMEM, StatementError.IOERR, StatementError.FULL)
	}

	@Test
	fun eachErrorHasTheExceptionRequeryThrowsForItsCode() {
		val source = File(jni, "android_database_SQLiteCommon.cpp").readText()
		val classes = mutableMapOf<String, String>()
		Regex("""((?:case SQLITE_\w+:.*\s+)+)exceptionClass = "([^"]+)"""").findAll(source).forEach { match ->
			Regex("""SQLITE_(\w+):""").findAll(match.groupValues[1]).forEach {
				classes[it.groupValues[1]] = match.groupValues[2].replace('/', '.')
			}
		}
		assertThat(classes).containsEntry("NOTADB", "android.database.sqlite.SQLiteDatabaseCorruptException")

		for (error in StatementError.entries) {
			val name = error.name.substringBefore('_')
			val expected = if (name == "ERROR") "android.database.sqlite.SQLiteException" else classes[name]
			assertWithMessage(error.name).that(error.exception().javaClass.name).isEqualTo(expected)
		}
	}
}
