package org.appdevforall.codeonthego.plugins.manager.services.sqltemplate

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProjectSqlFilesTest {
	private val root = Files.createTempDirectory("project").toFile()

	@After
	fun cleanUp() {
		root.deleteRecursively()
	}

	private fun write(
		path: String,
		text: String,
	) = File(root, path).apply {
		parentFile!!.mkdirs()
		writeText(text)
	}

	/** Room 2.8 output for a database with one entity and nothing else: no indices, foreignKeys or views keys. */
	private fun schema(
		version: Int,
		hash: String,
	) = """
		{
		"formatVersion": 1,
		"database": {
			"version": $version,
			"identityHash": "$hash",
			"entities": [
			{
				"tableName": "User",
				"createSql": "CREATE TABLE IF NOT EXISTS `${'$'}{TABLE_NAME}` (`id` INTEGER NOT NULL, `name` TEXT, PRIMARY KEY(`id`))",
				"fields": [
				{"fieldPath": "id", "columnName": "id", "affinity": "INTEGER", "notNull": true},
				{"fieldPath": "name", "columnName": "name", "affinity": "TEXT"}
				],
				"primaryKey": {"autoGenerate": false, "columnNames": ["id"]}
			}
			],
			"setupQueries": [
			"CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
			"INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '$hash')"
			]
		}
		}
		""".trimIndent()

	@Test
	fun `a schema missing indices, foreignKeys and views reads them as empty`() {
		val s = ProjectSqlFiles.parseRoomSchema(schema(3, "abc"), "com.example.AppDatabase", "app/schemas/x/3.json")!!
		assertThat(s.className).isEqualTo("com.example.AppDatabase")
		assertThat(s.version).isEqualTo(3)
		assertThat(s.identityHash).isEqualTo("abc")
		assertThat(s.views).isEmpty()
		val user = s.entities.single()
		assertThat(user["tableName"]).isEqualTo("User")
		assertThat(user["indices"] as List<*>).isEmpty()
		assertThat(user["foreignKeys"] as List<*>).isEmpty()
		assertThat(user["createSql"] as String).contains("\${TABLE_NAME}")
		val fields = user["fields"] as List<*>
		assertThat((fields[0] as Map<*, *>)["notNull"]).isEqualTo(true)
		assertThat((user["primaryKey"] as Map<*, *>)["columnNames"]).isEqualTo(listOf("id"))
	}

	@Test
	fun `indices, foreignKeys and views that are there are kept`() {
		val text =
			"""
			{"formatVersion": 1, "database": {"version": 2, "identityHash": "h", "entities": [
			{"tableName": "Book", "fields": [], "primaryKey": {"autoGenerate": true, "columnNames": ["id"]},
			"indices": [{"name": "index_Book_userId", "unique": false, "columnNames": ["userId"]}],
			"foreignKeys": [{"table": "User", "onDelete": "CASCADE", "columns": ["userId"], "referencedColumns": ["id"]}]}],
			"views": [{"viewName": "Names", "createSql": "CREATE VIEW `${'$'}{VIEW_NAME}` AS SELECT name FROM User"}]}}
			""".trimIndent()
		val s = ProjectSqlFiles.parseRoomSchema(text, "Db", "2.json")!!
		val book = s.entities.single()
		assertThat(((book["indices"] as List<*>).single() as Map<*, *>)["name"]).isEqualTo("index_Book_userId")
		assertThat(((book["foreignKeys"] as List<*>).single() as Map<*, *>)["onDelete"]).isEqualTo("CASCADE")
		assertThat(s.views.single()["viewName"]).isEqualTo("Names")
		assertThat((book["primaryKey"] as Map<*, *>)["autoGenerate"]).isEqualTo(true)
	}

	@Test
	fun `JSON that is not Room's is not a schema`() {
		assertThat(ProjectSqlFiles.parseRoomSchema("""{"version": 1}""", "a.B", "1.json")).isNull()
		assertThat(ProjectSqlFiles.parseRoomSchema("""{"formatVersion": 1, "database": {"version": 1}}""", "a.B", "1.json")).isNull()
		assertThat(ProjectSqlFiles.parseRoomSchema("not json", "a.B", "1.json")).isNull()
	}

	// F1089: a version past Int is not narrowed to another version, and a fraction is not a version.
	@Test(timeout = 10_000)
	fun `a database version that is not an exact Int is not a schema`() {
		val room = schema(3, "abc")
		// F1101: 1e2000000000 is refused on its text, at once, with no exact conversion.
		for (bad in listOf("4294967297", "1.5", "1e2000000000", "-1e2000000000", "1E2")) {
			val text = room.replace("\"version\": 3", "\"version\": $bad")
			assertThat(ProjectSqlFiles.parseRoomSchema(text, "c.D", "p")).isNull()
		}
	}

	// F1094: Room names the folder after the database class, and a Java class name may hold Unicode letters.
	@Test
	fun `a schema folder named after a class with Unicode letters is found`() {
		write("app/schemas/com.example.CaféDb/1.json", schema(1, "h1"))
		write("app/schemas/1bad.Name/1.json", schema(1, "h2"))
		assertThat(ProjectSqlFiles.roomSchemas(root).map { it.className }).containsExactly("com.example.CaféDb")
	}

	// F1090: the schemas kept are capped by size too, the cut reported; those before it are returned in order.
	@Test
	fun `the schemas kept stop at their size limit with a note`() {
		for (v in 1..3) write("app/schemas/com.example.Db/$v.json", schema(v, "h$v"))
		val size = schema(1, "h1").length.toLong()
		val notes = ArrayList<String>()
		val found = ProjectSqlFiles.roomSchemas(root, maxSchemaChars = 2 * size) { notes += it }
		assertThat(found.map { it.version }).containsExactly(1, 2).inOrder()
		assertThat(notes).containsExactly(
			"stopped at ${2 * size} characters of schemas kept: app/schemas/com.example.Db/3.json was not kept, and 0 more files were not read",
		)
	}

	// U9: Room writes formatVersion as a number; null or a string is not Room's.
	@Test
	fun `a file whose formatVersion is not a number is not a schema`() {
		val room = schema(3, "abc")
		assertThat(ProjectSqlFiles.parseRoomSchema(room, "c.D", "p")).isNotNull()
		for (bad in listOf("null", "\"1\"")) {
			val text = room.replace("\"formatVersion\": 1", "\"formatVersion\": $bad")
			assertThat(ProjectSqlFiles.parseRoomSchema(text, "c.D", "p")).isNull()
		}
	}

	// F1107: formatVersion is checked on its text, as database.version is: plain digits only.
	@Test
	fun `a formatVersion that is not plain digits is not a schema`() {
		val room = schema(3, "abc")
		// F1120: Room reads formatVersion as an Int, so digits past Int.MAX_VALUE are not Room's either.
		for (bad in listOf("1.5", "1e0", "-1", "1.0", "2147483648", "9999999999")) {
			val text = room.replace("\"formatVersion\": 1", "\"formatVersion\": $bad")
			assertThat(ProjectSqlFiles.parseRoomSchema(text, "c.D", "p")).isNull()
		}
		val widest = room.replace("\"formatVersion\": 1", "\"formatVersion\": 2147483647")
		assertThat(ProjectSqlFiles.parseRoomSchema(widest, "c.D", "p")?.version).isEqualTo(3)
		assertThat(ProjectSqlFiles.parseRoomSchema(room, "c.D", "p")?.version).isEqualTo(3)
	}

	@Test
	fun `finds the exported schemas, skipping build output and hidden folders`() {
		write("app/schemas/com.example.AppDatabase/1.json", schema(1, "h1"))
		write("app/schemas/com.example.AppDatabase/2.json", schema(2, "h2"))
		write("lib/schemas/com.example.CacheDb/1.json", schema(1, "c1"))
		write("app/build/intermediates/room/schemas/com.example.AppDatabase/3.json", schema(3, "copy"))
		write(".gradle/com.example.AppDatabase/4.json", schema(4, "hidden"))
		write("app/src/main/assets/data/1.json", """{"not": "room"}""")
		val found = ProjectSqlFiles.roomSchemas(root)
		assertThat(found.map { "${it.className} ${it.version} ${it.identityHash} ${it.path}" })
			.containsExactly(
				"com.example.AppDatabase 1 h1 app/schemas/com.example.AppDatabase/1.json",
				"com.example.AppDatabase 2 h2 app/schemas/com.example.AppDatabase/2.json",
				"com.example.CacheDb 1 c1 lib/schemas/com.example.CacheDb/1.json",
			).inOrder()
	}

	@Test
	fun `lists the sql templates`() {
		write("sqlite/report.sql.peb", "SELECT 1")
		write("app/sqlite/a.sql.peb", "SELECT 2")
		write("sqlite/notes.peb", "not sql")
		write("build/out.sql.peb", "copied")
		assertThat(ProjectSqlFiles.templates(root)).containsExactly("app/sqlite/a.sql.peb", "sqlite/report.sql.peb").inOrder()
	}

	@Test
	fun `a schema file nested too deep is skipped and the others are still found`() {
		val depth = ProjectSqlFiles.MAX_JSON_DEPTH * 2
		val head = """{"formatVersion": 1, "database": {"version": 1, "identityHash": "h", "entities": ["""
		val deep = head + "[".repeat(depth) + "]".repeat(depth) + "]}}"
		write("app/schemas/com.example.Deep/1.json", deep)
		write("app/schemas/com.example.Fine/1.json", schema(1, "ok"))
		assertThat(ProjectSqlFiles.roomSchemas(root).map { it.className }).containsExactly("com.example.Fine")
	}

	@Test
	fun `past the limit, the entries kept are the first in the documented order, wherever the walk met them`() {
		val per = ProjectSqlFiles.MAX_MATCHES * 3 / 4
		for (dir in listOf("a", "z")) for (i in 0 until per) write("$dir/t$i.sql.peb", "x")
		val all = (listOf("a", "z").flatMap { d -> (0 until per).map { "$d/t$it.sql.peb" } }).sorted()
		assertThat(ProjectSqlFiles.templates(root)).containsExactlyElementsIn(all.take(ProjectSqlFiles.MAX_MATCHES)).inOrder()
	}

	@Test
	fun `readBounded refuses a link, a folder and a file over the limit`() {
		val real = write("real.txt", "hello")
		assertThat(ProjectSqlFiles.readBounded(real)).isEqualTo("hello")
		val link = File(root, "link.txt")
		Files.createSymbolicLink(link.toPath(), real.toPath())
		assertThrows(java.io.IOException::class.java) { ProjectSqlFiles.readBounded(link) }
		assertThrows(java.io.IOException::class.java) { ProjectSqlFiles.readBounded(File(root, "nope")) }
		val folder = File(root, "dir").apply { mkdirs() }
		assertThrows(java.io.IOException::class.java) { ProjectSqlFiles.readBounded(folder) }
		val exact = write("exact.txt", "a".repeat(ProjectSqlFiles.MAX_FILE_BYTES.toInt()))
		assertThat(ProjectSqlFiles.readBounded(exact)).hasLength(ProjectSqlFiles.MAX_FILE_BYTES.toInt())
		val over = write("over.txt", "a".repeat(ProjectSqlFiles.MAX_FILE_BYTES.toInt() + 1))
		assertThrows(ProjectSqlFiles.TooLarge::class.java) { ProjectSqlFiles.readBounded(over) }
	}

	// F03: one rule for a file that is a link, for listing and for reading.
	@Test
	fun `a schema or template that is a link inside the project is listed and read, one that leads outside is skipped with a note`() {
		val real = root.canonicalFile
		val outside = Files.createTempDirectory("outside").toFile()
		try {
			File(outside, "9.json").writeText(schema(9, "out"))
			File(outside, "o.sql.peb").writeText("SELECT 1")
			write("app/schemas/com.example.AppDatabase/1.json", schema(1, "h1"))
			write("sql/real.sql.peb", "SELECT 1")
			val schemaDir = File(real, "app/schemas/com.example.AppDatabase")
			Files.createSymbolicLink(File(schemaDir, "2.json").toPath(), File(schemaDir, "1.json").toPath())
			Files.createSymbolicLink(File(schemaDir, "9.json").toPath(), File(outside, "9.json").toPath())
			Files.createSymbolicLink(File(real, "sql/inside.sql.peb").toPath(), File(real, "sql/real.sql.peb").toPath())
			Files.createSymbolicLink(File(real, "sql/outside.sql.peb").toPath(), File(outside, "o.sql.peb").toPath())

			val notes = ArrayList<String>()
			val found = ProjectSqlFiles.roomSchemas(real) { notes += it }
			assertThat(found.map { "${it.version} ${it.path}" })
				.containsExactly(
					"1 app/schemas/com.example.AppDatabase/1.json",
					// Read through the link, so it holds what 1.json holds.
					"1 app/schemas/com.example.AppDatabase/2.json",
				).inOrder()
			assertThat(notes)
				.containsExactly("app/schemas/com.example.AppDatabase/9.json was skipped: it is a link to a file outside the project")

			notes.clear()
			assertThat(ProjectSqlFiles.templates(real) { notes += it }).containsExactly("sql/inside.sql.peb", "sql/real.sql.peb").inOrder()
			assertThat(notes).containsExactly("sql/outside.sql.peb was skipped: it is a link to a file outside the project")
		} finally {
			outside.deleteRecursively()
		}
	}

	@Test
	fun `a schema that cannot be read is reported to the caller, not dropped silently`() {
		write("app/schemas/com.example.AppDatabase/1.json", "a".repeat(ProjectSqlFiles.MAX_FILE_BYTES.toInt() + 1))
		val notes = ArrayList<String>()
		assertThat(ProjectSqlFiles.roomSchemas(root.canonicalFile) { notes += it }).isEmpty()
		assertThat(notes.single()).startsWith("app/schemas/com.example.AppDatabase/1.json was skipped: larger than")
	}

	// T35: files that are not Room's do not use up the limit, and the files read have a limit of their own, reported.
	@Test
	fun `JSON that is not Room's does not crowd out the schemas, and the reading stops at its own limit with a note`() {
		val junk = """{"not": "room"}"""
		for (i in 1..ProjectSqlFiles.MAX_MATCHES) write("schemas/a.Junk/$i.json", junk)
		write("schemas/b.Real/1.json", schema(1, "h1"))
		val notes = ArrayList<String>()
		assertThat(ProjectSqlFiles.roomSchemas(root) { notes += it }.map { it.className }).containsExactly("b.Real")
		assertThat(notes).isEmpty()

		for (i in ProjectSqlFiles.MAX_MATCHES + 1..ProjectSqlFiles.MAX_SCHEMA_FILES_READ) write("schemas/a.Junk/$i.json", junk)
		assertThat(ProjectSqlFiles.roomSchemas(root) { notes += it }).isEmpty()
		assertThat(notes).containsExactly(
			"stopped after reading ${ProjectSqlFiles.MAX_SCHEMA_FILES_READ} schema files: 1 more were not read",
		)
	}

	// T37: an interrupt while the schemas are read stops the call, and is not taken for one file's error.
	@Test
	fun `an interrupt while the schema files are read throws InterruptedException`() {
		write("app/schemas/com.example.A/1.json", "a".repeat(ProjectSqlFiles.MAX_FILE_BYTES.toInt() + 1))
		write("app/schemas/com.example.B/1.json", schema(1, "h1"))
		try {
			// The first file is reported as skipped (too large); the interrupt comes then, before the second is read.
			assertThrows(InterruptedException::class.java) {
				ProjectSqlFiles.roomSchemas(root.canonicalFile) { Thread.currentThread().interrupt() }
			}
		} finally {
			Thread.interrupted()
		}
	}
}
