package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TableConditionCheckTest {
	/** Each database's tables, and each table's columns; null columns cannot be read. */
	private val databases =
		mutableMapOf<String, Map<String, List<String>?>>(
			"/data/a.db" to mapOf("user" to listOf("id", "name", "email"), "user_log" to listOf("id", "at")),
		)
	private val locked = mutableSetOf<String>()
	private var now = 0L

	private val engine =
		FakeDebugEngine({ path, writable, sql, args ->
			check(!writable)
			if (path in locked) now += 3000
			if (path in locked) throw DebugEngineException(5, "database is locked")
			val tables = databases.getValue(path)
			val columns = { tables.getValue(args.single() as String) ?: throw DebugEngineException(1, "no such module: x") }
			val names =
				when {
					"sqlite_master" in sql -> tables.keys.toList()
					else -> columns()
				}
			QueryResult(listOf("name"), names.map { listOf(it) }, 0, false)
		})

	private fun check(
		table: String?,
		column: String?,
		includeLibraryDatabases: Boolean = false,
	): TableConditionCheck.Result {
		engine.appConnections.clear()
		databases.keys.forEachIndexed { i, path -> engine.appConnections += AppConnection(i.toLong(), path, false, false, 0, 0) }
		val regex = { s: String -> Regex(s, RegexOption.IGNORE_CASE) }
		val result =
			TableConditionCheck(engine) { now }.check(
				TableCondition(table?.let(regex), TableCondition.COLUMN_VERBS, column?.let(regex)),
				includeLibraryDatabases,
			)
		assertThat(engine.closedServerConnections).isEqualTo(engine.openedServerConnections.size)
		assertThat(result.error == null || result.warning == null).isTrue()
		return result
	}

	private fun assertFound(
		table: String?,
		column: String?,
	) {
		val result = check(table, column)
		assertThat(result.error).isNull()
		assertThat(result.warning).isNull()
	}

	@Test
	fun namesThatExistAreFine() {
		assertFound("USER", "Email")
		assertFound("user", null)
		assertFound("user", "e.*")
		assertFound(null, "at")
		assertFound("user.*", "at")
	}

	@Test
	fun aColumnThatTheTableDoesNotHaveIsAnErrorThatNamesTheClosest() {
		val result = check("user", "emial")
		assertThat(result.error)
			.isEqualTo("Table user has no column that matches emial. Did you mean email? Its columns: id, name, email.")
		assertThat(result.wayThrough)
			.isEqualTo("If the app is adding the column in a transaction it has not committed, send (user) as table_pattern.")
		assertThat(check("user", "at").error).startsWith("Table user has no column that matches at. Its columns: id, name, email.")
		// What the error says to send instead.
		assertThat(check("(user)", "emial").warning).startsWith("No table that matches (user) has a column that matches emial")
		// A pattern has no closest name.
		assertThat(check("user", "emial.*").error).doesNotContain("Did you mean")
	}

	@Test
	fun aTableThatDoesNotExistYetIsAWarning() {
		val result = check("usr", "whatever")

		assertThat(result.error).isNull()
		assertThat(result.warning).contains("matches usr")
		assertThat(result.warning).contains("Did you mean user?")
		assertThat(check("order", null).warning).doesNotContain("Did you mean")
	}

	@Test
	fun aPatternWithNoTableThatHasTheColumnIsAWarning() {
		assertThat(check("user.*", "nme").warning).contains("Did you mean name?")
		assertThat(check(null, "nme").warning).startsWith("No table has a column that matches nme")
	}

	@Test
	fun theColumnCanBeInAnyDatabaseWithTheTable() {
		databases["/data/b.db"] = mapOf("user" to listOf("id", "phone"))

		assertFound("user", "phone")
		assertThat(check("user", "fax").error).contains("Its columns: id, name, email, phone.")
	}

	@Test
	fun everyTableHasARowid() {
		assertFound("user", "rowid")
		assertThat(check("user", "emial").error).doesNotContain("ROWID")
	}

	@Test
	fun anInMemoryDatabaseCountsAsUnread() {
		// What a second connection to it would show.
		databases[""] = emptyMap()

		assertThat(check("cache", "key").warning).isEqualTo(
			"No table that matches cache was found. Not every table could be read: one can be locked by a paused statement, or in memory.",
		)
		assertThat(check("user", "phone").warning).startsWith("No column that matches phone was found in table user.")
		assertThat(check("user.*", "phone").warning).startsWith("No table that matches user.* was found with a column")
		assertFound("user", "email")
	}

	@Test
	fun nothingIsRefusedForWhatCouldNotBeRead() {
		databases["/data/b.db"] = mapOf("user" to listOf("phone"))
		locked += "/data/b.db"
		assertThat(check("user", "phone").warning).contains("could be read")

		locked.clear()
		databases["/data/b.db"] = mapOf("user" to null)
		assertThat(check("user", "phone").warning).contains("could be read")
		// An unreadable table's name is enough without a column.
		assertFound("user", null)
	}

	@Test
	fun lockedDatabasesDoNotEachAddTheirWait() {
		repeat(5) { databases["/data/locked$it.db"] = emptyMap() }
		locked += databases.keys - "/data/a.db"

		check("user", "phone")

		assertThat(now).isEqualTo(6000)
	}

	@Test
	fun withoutAnOpenDatabaseNothingIsChecked() {
		databases.clear()
		assertThat(check("user", "id").warning).contains("no database open")
	}

	@Test
	fun aLibrarysDatabaseCountsOnlyWhenIncluded() {
		databases.clear()
		databases["/data/androidx.work.workdb"] = mapOf("WorkSpec" to listOf("state"))

		assertThat(check("workspec", "stat").warning).contains("no database open")
		assertThat(check("workspec", "stat", includeLibraryDatabases = true).error).contains("Did you mean state?")
	}

	@Test
	fun editDistanceCountsInsertionsDeletionsAndReplacements() {
		assertThat(TableConditionCheck.editDistance("kitten", "SITTING")).isEqualTo(3)
		assertThat(TableConditionCheck.editDistance("", "abc")).isEqualTo(3)
		assertThat(TableConditionCheck.editDistance("a", "A")).isEqualTo(0)
	}
}
