package org.appdevforall.codeonthego.documentation

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.google.common.truth.Truth.assertThat
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.appdevforall.codeonthego.utils.BrotliDictionaryCodec
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Covers the pipeline both documentation transports read through (ADFA-5176): what a lookup reports,
 * how chunked rows are reassembled, and what a debug-database swap does to the handle and to the
 * generation counter these tests read a swap off.
 *
 * The database itself is a mock. These tests are about this class's decisions, and a real
 * SQLiteDatabase needs a device; the on-device behavior is covered by WebServerTest and by the
 * brotli decode tests in the app module.
 */
class DocumentationContentSourceTest {
	@get:Rule
	val folder = TemporaryFolder()

	private lateinit var installedFile: File
	private lateinit var debugFile: File

	@Before
	fun setUp() {
		installedFile = folder.newFile("documentation.db")
		// Not created: a debug database that does not exist is the normal case.
		debugFile = File(folder.root, "debug-documentation.db")

		mockkStatic(SQLiteDatabase::class)
	}

	@After
	fun tearDown() {
		unmockkAll()
	}

	// The template rows these tests store are plain text, and :common's tests have no brotli4j native
	// to compress them with, so the decode is the identity unless a test says otherwise. The Brotli
	// decode itself is covered in :app, by CompressedTemplateTest.
	private fun source(
		debugCheckIntervalMs: Long = 1_000,
		decode: (BrotliDictionaryCodec, ByteArray) -> ByteArray = { _, body -> body },
	) = DocumentationContentSource(installedFile, debugFile, debugCheckIntervalMs, decode)

	private val reversing: (BrotliDictionaryCodec, ByteArray) -> ByteArray = { _, body -> body.reversedArray() }

	// For non-ASCII text, whose UTF-8 bytes reversed are not UTF-8: reverses the characters instead.
	private val reversingChars: (BrotliDictionaryCodec, ByteArray) -> ByteArray =
		{ _, body -> body.toString(Charsets.UTF_8).reversed().toByteArray(Charsets.UTF_8) }

	/** A Content row as the source's query sees it. */
	private fun contentCursor(
		bytes: ByteArray? = "hello".toByteArray(),
		mimeType: String = "text/plain",
		compression: String = "none",
		templateId: Int = 0,
		rowCount: Int = 1,
	) = mockk<Cursor>(relaxed = true) {
		every { count } returns rowCount
		every { moveToFirst() } returns (rowCount > 0)
		every { getBlob(0) } returns bytes
		every { getString(1) } returns mimeType
		every { getString(2) } returns compression
		every { getInt(3) } returns templateId
		// No ContentBlockItems row, for the query that joins it; the other query has no column 4.
		every { isNull(4) } returns true
	}

	private fun database(contentCursor: Cursor): SQLiteDatabase =
		mockk<SQLiteDatabase>(relaxed = true) {
			every { rawQuery(match { it.contains("FROM   Content") }, any()) } returns contentCursor
		}

	/** A database that declares [major] in ADFA-5220's version table, or none when null. */
	private fun database(
		contentCursor: Cursor,
		declaredMajorVersion: Int?,
		dictionary: ByteArray? = "test-dictionary".toByteArray(),
	): SQLiteDatabase =
		mockk<SQLiteDatabase>(relaxed = true) {
			every { rawQuery(match { it.contains("FROM   Content") }, any()) } returns contentCursor
			declaresMajorVersion(declaredMajorVersion)
			every {
				rawQuery(match { it.contains("FROM sqlite_master") && it.contains("CompressionDictionary") }, null)
			} returns mockk<Cursor>(relaxed = true) { every { moveToFirst() } returns (dictionary != null) }
			every { rawQuery(match { it.contains("SELECT data FROM CompressionDictionary") }, null) } returns
				mockk<Cursor>(relaxed = true) {
					every { moveToFirst() } returns (dictionary != null)
					every { getBlob(0) } returns dictionary
				}
		}

	/** Stubs ADFA-5220's version table on this mock: declaring [major], or no table when null. */
	private fun SQLiteDatabase.declaresMajorVersion(major: Int?) {
		every {
			rawQuery(match { it.contains("FROM   sqlite_master") && it.contains("DocumentationDatabaseVersion") }, any())
		} returns mockk<Cursor>(relaxed = true) { every { moveToFirst() } returns (major != null) }
		if (major != null) {
			every { rawQuery(match { it.contains("FROM   DocumentationDatabaseVersion") }, any()) } returns
				mockk<Cursor>(relaxed = true) {
					every { moveToFirst() } returns true
					every { isNull(0) } returns false
					every { getInt(0) } returns major
				}
		}
	}

	// ADFA-5220: the dictionary is gated on the version the database declares, not on whether a
	// CompressionDictionary table happens to exist. These three cover the gate that WebServerTest
	// used to own before the decode moved into this class.
	@Test
	fun `a database declaring a version below 2 is never asked for a dictionary`() {
		assertDictionaryRead(declaredMajorVersion = 1, expected = 0)
	}

	@Test
	fun `a database with no version table is never asked for a dictionary`() {
		assertDictionaryRead(declaredMajorVersion = null, expected = 0)
	}

	// The gate is a floor, not a match: a later format still carries the dictionary.
	@Test
	fun `a database declaring a version above 2 still loads the dictionary`() {
		assertDictionaryRead(declaredMajorVersion = 3, expected = 1)
	}

	/**
	 * The dictionary cursors are stubbed as *available* in every case, including the ones expecting
	 * zero reads: that is what makes this a test of the gate rather than of a missing table.
	 */
	private fun assertDictionaryRead(
		declaredMajorVersion: Int?,
		expected: Int,
	) {
		val database = database(contentCursor(compression = "brotli"), declaredMajorVersion)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		source().use { it.lookup("a/page.html") }

		verify(exactly = expected) {
			database.rawQuery(match { it.contains("SELECT data FROM CompressionDictionary") }, null)
		}
		// The version itself is always consulted -- that is the gate being reached at all.
		verify(atLeast = 1) {
			database.rawQuery(match { it.contains("FROM   sqlite_master") && it.contains("DocumentationDatabaseVersion") }, any())
		}
	}

	// ADFA-6683: from documentation version 4 some rows are stored in content blocks, which only the
	// query joining ContentBlockItems finds. The declared version picks the query, never the tables:
	// these mocks would answer either. Blocked rows themselves are served in :app, by
	// ContentBlockSourceTest, since a block is Brotli.
	@Test
	fun `a database declaring version 4 reads its rows with their block items`() {
		assertContentQuery(declaredMajorVersion = 4, blocked = true)
	}

	// The gate is a floor, not a match: a later major is read as 4.
	@Test
	fun `a database declaring a version above 4 reads its rows with their block items`() {
		assertContentQuery(declaredMajorVersion = 5, blocked = true)
	}

	@Test
	fun `a database declaring version 3 reads its rows as they are`() {
		assertContentQuery(declaredMajorVersion = 3, blocked = false)
	}

	@Test
	fun `a database declaring no version reads its rows as they are`() {
		assertContentQuery(declaredMajorVersion = null, blocked = false)
	}

	@Test
	fun `the version that picks the query is read once per database`() {
		val database = database(contentCursor(bytes = "page".toByteArray()), declaredMajorVersion = 4)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source()
		source.lookup("a/page.html")
		clearMocks(database, answers = false, recordedCalls = true)

		repeat(3) { assertThat(text(source.lookup("a/page.html"))).isEqualTo("page") }

		verify(exactly = 0) { database.rawQuery(match { it.contains("FROM   DocumentationDatabaseVersion") }, any()) }
		verify(exactly = 3) { database.rawQuery(match { it.contains("LEFT JOIN ContentBlockItems") }, any()) }
	}

	// Never read as "no blocks", which would serve every blocked row's empty content, and not cached:
	// the next read asks again.
	@Test
	fun `a failure to read the version fails the read, and the next read asks again`() {
		val database = database(contentCursor(bytes = "page".toByteArray()), declaredMajorVersion = 4)
		var versionReadable = false
		every { database.rawQuery(match { it.contains("FROM   DocumentationDatabaseVersion") }, any()) } answers {
			if (!versionReadable) throw SQLiteException("disk I/O error (code 10)")
			mockk<Cursor>(relaxed = true) {
				every { moveToFirst() } returns true
				every { isNull(0) } returns false
				every { getInt(0) } returns 4
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source()

		val failed = source.lookup("a/page.html")

		assertThat(failed).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((failed as DocumentationLookup.Failed).cause).isInstanceOf(SQLiteException::class.java)
		verify(exactly = 0) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }

		versionReadable = true

		assertThat(text(source.lookup("a/page.html"))).isEqualTo("page")
		verify(exactly = 1) { database.rawQuery(match { it.contains("LEFT JOIN ContentBlockItems") }, any()) }
	}

	private fun assertContentQuery(
		declaredMajorVersion: Int?,
		blocked: Boolean,
	) {
		val database = database(contentCursor(bytes = "page".toByteArray()), declaredMajorVersion)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().use { it.lookup("a/page.html") }

		assertThat(text(lookup)).isEqualTo("page")
		verify(exactly = if (blocked) 1 else 0) {
			database.rawQuery(match { it.contains("LEFT JOIN ContentBlockItems") }, any())
		}
		verify(exactly = if (blocked) 0 else 1) {
			database.rawQuery(match { it.contains("FROM   Content") && !it.contains("ContentBlockItems") }, any())
		}
	}

	private fun text(lookup: DocumentationLookup): String =
		((lookup as? DocumentationLookup.Found) ?: throw AssertionError("expected Found, got $lookup"))
			.content.bytes
			.toString(Charsets.UTF_8)

	@Test
	fun `lookup returns the row for a path`() {
		val database = database(contentCursor(bytes = "page".toByteArray(), mimeType = "text/html"))
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("i/index.html")

		assertThat(lookup).isInstanceOf(DocumentationLookup.Found::class.java)
		val content = (lookup as DocumentationLookup.Found).content
		assertThat(content.bytes.toString(Charsets.UTF_8)).isEqualTo("page")
		assertThat(content.mimeType).isEqualTo("text/html")
	}

	@Test
	fun `lookup reports an unknown path as not found`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database(contentCursor(rowCount = 0))

		assertThat(source().lookup("nope")).isEqualTo(DocumentationLookup.NotFound)
	}

	@Test
	fun `lookup reports duplicate rows as ambiguous, since the path is meant to be unique`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database(contentCursor(rowCount = 2))

		val lookup = source().lookup("i/index.html")

		assertThat(lookup).isEqualTo(DocumentationLookup.Ambiguous(2))
	}

	// With the file unchanged, a failure is the read's own, and reading it again would only repeat it.
	@Test
	fun `lookup reports a read that throws rather than propagating it or reading it again`() {
		val database =
			mockk<SQLiteDatabase>(relaxed = true) {
				every { rawQuery(match { it.contains("FROM   Content") }, any()) } throws IllegalStateException("boom")
			}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("i/index.html")

		assertThat(lookup).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((lookup as DocumentationLookup.Failed).cause).hasMessageThat().isEqualTo("boom")
		verify(exactly = 1) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	// NOT NULL in the schema, but a debug database can hold one: the page fails, naming the row.
	@Test
	fun `a row with NULL content fails the page, naming the row`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database(contentCursor(bytes = null))

		val lookup = source().lookup("a/page.html")

		assertThat(lookup).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((lookup as DocumentationLookup.Failed).cause)
			.hasMessageThat()
			.isEqualTo("Content row 'a/page.html' has NULL content")
	}

	// Stored Content.path rows in the shipped database are percent-encoded (e.g.
	// `t/Draft%20%20Tutorial.html`, whose own markup references its siblings the same way), so the
	// raw request target is what matches and must be queried verbatim, not decoded first.
	@Test
	fun `a percent-encoded request target is queried verbatim and found`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val result = source().lookupRequestPath("t/Draft%20%20Tutorial.html")

		assertThat(result.queriedPath).isEqualTo("t/Draft%20%20Tutorial.html")
		assertThat(result.lookup).isInstanceOf(DocumentationLookup.Found::class.java)
		verify(exactly = 1) {
			database.rawQuery(match { it.contains("FROM   Content") }, arrayOf("t/Draft%20%20Tutorial.html"))
		}
	}

	// A database ingested with decoded paths keeps working: the decoded form is the fallback.
	@Test
	fun `the decoded form is tried when the raw target misses`() {
		val database =
			mockk<SQLiteDatabase>(relaxed = true) {
				every { rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
					if (secondArg<Array<String>>()[0] == "a/my file.html") {
						contentCursor(bytes = "page".toByteArray())
					} else {
						contentCursor(rowCount = 0)
					}
				}
			}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val result = source().lookupRequestPath("a/my%20file.html")

		assertThat(result.queriedPath).isEqualTo("a/my file.html")
		assertThat(result.lookup).isInstanceOf(DocumentationLookup.Found::class.java)
	}

	// URLDecoder turns "+" into a space; a stored path containing a literal plus must survive --
	// and since the protected decode is then the identity, there is no second query to make.
	@Test
	fun `a plus stays a plus, and an unchanged decode is not queried twice`() {
		val database = database(contentCursor(rowCount = 0))
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val result = source().lookupRequestPath("a/c++.html")

		assertThat(result.queriedPath).isEqualTo("a/c++.html")
		assertThat(result.lookup).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 1) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	// A malformed escape is not a reason to fail the request: the verbatim lookup already ran, and
	// there is no decoded form left to try.
	@Test
	fun `a malformed escape is looked up verbatim rather than failing the request`() {
		val database = database(contentCursor(rowCount = 0))
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val result = source().lookupRequestPath("a/%zz.html")

		assertThat(result.queriedPath).isEqualTo("a/%zz.html")
		assertThat(result.lookup).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 1) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	@Test
	fun `lookup says not found when the database cannot be opened at all`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } throws IllegalStateException("cannot open")

		assertThat(source().lookup("i/index.html")).isEqualTo(DocumentationLookup.NotFound)
	}

	@Test
	fun `content split across rows is reassembled in order`() {
		val first = ByteArray(DocumentationContentSource.CONTENT_CHUNK_SIZE) { 'a'.code.toByte() }
		val second = ByteArray(DocumentationContentSource.CONTENT_CHUNK_SIZE) { 'b'.code.toByte() }
		val third = "tail".toByteArray()

		val chunkCursors =
			listOf(second, third).map { chunk ->
				mockk<Cursor>(relaxed = true) {
					every { moveToFirst() } returns true
					every { getBlob(0) } returns chunk
				}
			}
		val database =
			mockk<SQLiteDatabase>(relaxed = true) {
				every { rawQuery(match { it.contains("FROM   Content") }, any()) } returns contentCursor(bytes = first)
				every { rawQuery(match { it.startsWith("SELECT content FROM Content") }, arrayOf("big-1")) } returns chunkCursors[0]
				every { rawQuery(match { it.startsWith("SELECT content FROM Content") }, arrayOf("big-2")) } returns chunkCursors[1]
			}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("big")

		val bytes = (lookup as DocumentationLookup.Found).content.bytes
		assertThat(bytes.size).isEqualTo(first.size + second.size + third.size)
		assertThat(bytes.copyOfRange(bytes.size - third.size, bytes.size).toString(Charsets.UTF_8)).isEqualTo("tail")
	}

	@Test
	fun `a templated row comes back rendered, so no caller needs the template engine`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Hello Kotlin!")
	}

	@Test
	fun `a template pulls in another one by name, so pages can share partials`() {
		val database =
			templatedDatabase(
				"page.peb" to """Hello {{ who }}! {% include "nav.peb" %}""",
				"nav.peb" to "[nav]",
			)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Hello Kotlin! [nav]")
	}

	@Test
	fun `a template inherits a layout, filling in its blocks`() {
		val database =
			templatedDatabase(
				"page.peb" to """{% extends "layout.pebble" %}{% block body %}Hello {{ who }}!{% endblock %}""",
				"layout.pebble" to "<main>{% block body %}{% endblock %}</main>",
			)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("<main>Hello Kotlin!</main>")
	}

	// The ADFA-5405 regression: with Pebble's StringLoader the reference resolved to itself, so the
	// page rendered the literal text "nav.peb" and nothing said the partial was missing.
	@Test
	fun `a reference to a template that is not in the database fails the lookup`() {
		val database = templatedDatabase("page.peb" to """Hello! {% include "nav.peb" %}""")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(source().lookup("k/html/basic-syntax.html")).isInstanceOf(DocumentationLookup.Failed::class.java)
	}

	@Test
	fun `a well-known template renders by name, with no Content row of its own`() {
		val database = templatedDatabase("bookshelf" to "Books for {{ who }}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val rendered =
			source().renderNamedTemplate("bookshelf", "/bookshelf") { """{"who": "Kotlin"}""".toByteArray() }

		assertThat(rendered.toString(Charsets.UTF_8)).isEqualTo("Books for Kotlin")
	}

	@Test
	fun `a template context that carries nothing is rejected rather than rendered`() {
		val database = templatedDatabase("bookshelf" to "Books for {{ who }}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source()

		assertThrows(IllegalStateException::class.java) {
			source.renderNamedTemplate("bookshelf", "/bookshelf") { "null".toByteArray() }
		}
	}

	// ADFA-5405 made cycles reachable: before it, a reference resolved to itself and never recursed.
	// Pebble has no cycle detection and resolves one by recursing until the stack ends, and a
	// StackOverflowError is an Error -- it passes through every catch on the serving path, so the
	// client would get a closed socket with no status line.
	@Test
	fun `a reference cycle between templates fails the lookup instead of unwinding the stack`() {
		val database =
			templatedDatabase(
				"page.peb" to """{% include "other.peb" %}""",
				"other.peb" to """{% include "page.peb" %}""",
			)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html")

		assertThat(lookup).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((lookup as DocumentationLookup.Failed).cause).hasMessageThat().contains("reference cycle")
	}

	// PebbleException formats its message as "<text> (<file>:<line>)" and the loader throws with both
	// null, so passing message straight to a response body appends "(?:?)".
	@Test
	fun `a failed render reports the engine's text without its placeholder padding`() {
		val database = templatedDatabase("page.peb" to """Hello! {% include "nav.peb" %}""")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html") as DocumentationLookup.Failed

		assertThat(lookup.cause).hasMessageThat().isEqualTo("Template 'nav.peb' not found in the database")
	}

	// The other half of the padding fix: getPebbleMessage() drops the "(<file>:<line>)" suffix, which
	// is what a parse error uses to say which template and line to go and fix. Only the loader's own
	// throws, which carry neither, should lose it.
	@Test
	fun `a broken template keeps the file and line the engine reports`() {
		val database = templatedDatabase("page.peb" to "Hello\n{% if %}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source().lookup("k/html/basic-syntax.html") as DocumentationLookup.Failed

		assertThat(lookup.cause).hasMessageThat().contains("page.peb")
		assertThat(lookup.cause).hasMessageThat().contains("2")
	}

	@Test
	fun `a template is compiled once and reused for the next page that needs it`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source()
		repeat(3) { source.lookup("k/html/basic-syntax.html") }

		verify(exactly = 1) { database.rawQuery(match { it.contains("WHERE id = ?") }, arrayOf("7")) }
		verify(exactly = 1) { database.rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("page.peb")) }
	}

	@Test
	fun `a missing template row is reported as a failed lookup, not a crash`() {
		val database =
			mockk<SQLiteDatabase>(relaxed = true) {
				every { rawQuery(match { it.contains("FROM   Content") }, any()) } returns
					contentCursor(bytes = "{}".toByteArray(), templateId = 7)
				every { rawQuery(match { it.contains("WHERE id = ?") }, arrayOf("7")) } returns missingRowCursor()
			}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(source().lookup("k/html/basic-syntax.html")).isInstanceOf(DocumentationLookup.Failed::class.java)
	}

	// ADFA-6618: the pipeline drops Help+Manual's jstopics copies, and the page's JSON stands in.
	@Test
	fun `a missing jstopics file is rendered from its page's JSON with the jstopics template`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase()

		val lookup = jsTopic("i/jstopics/debug-enable.js") as DocumentationLookup.Found

		assertThat(lookup.content.bytes.toString(Charsets.UTF_8)).isEqualTo("""hmLoadTopic({hmTitle:"Enable the debugger"});""")
		assertThat(lookup.content.mimeType).isEqualTo("text/javascript")
	}

	@Test
	fun `a stored jstopics row is served as it is, with no rendering`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			jsTopicDatabase(storedCopies = mapOf("i/jstopics/debug-enable.js" to "stored"))

		val lookup = jsTopic("i/jstopics/debug-enable.js") as DocumentationLookup.Found

		assertThat(lookup.content.bytes.toString(Charsets.UTF_8)).isEqualTo("stored")
	}

	// The raw form misses and its page would render, but the decoded form has a stored row: it wins.
	@Test
	fun `a stored jstopics row under the decoded path wins over rendering the raw one`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			jsTopicDatabase(page = "i/a%20b.html", storedCopies = mapOf("i/jstopics/a b.js" to "stored"))

		val lookup = jsTopic("i/jstopics/a%20b.js") as DocumentationLookup.Found

		assertThat(lookup.content.bytes.toString(Charsets.UTF_8)).isEqualTo("stored")
	}

	@Test
	fun `a jstopics file is rendered from a page found only under the decoded path`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(page = "i/a b.html")

		val result = source().lookupRequestPath("i/jstopics/a%20b.js")

		assertThat(result.queriedPath).isEqualTo("i/jstopics/a b.js")
		assertThat((result.lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("""hmLoadTopic({hmTitle:"Enable the debugger"});""")
	}

	@Test
	fun `a jstopics miss stays not found when the database has no jstopics template`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(jsTopicTemplate = null)

		assertThat(jsTopic("i/jstopics/debug-enable.js")).isEqualTo(DocumentationLookup.NotFound)
	}

	@Test
	fun `a jstopics miss stays not found when its page is plain HTML`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(pageTemplateId = 0)

		assertThat(jsTopic("i/jstopics/debug-enable.js")).isEqualTo(DocumentationLookup.NotFound)
	}

	@Test
	fun `a jstopics miss stays not found when its page uses another template`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(pageTemplate = "page.peb")

		assertThat(jsTopic("i/jstopics/debug-enable.js")).isEqualTo(DocumentationLookup.NotFound)
	}

	@Test
	fun `a jstopics miss stays not found when it has no page`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase()

		assertThat(jsTopic("i/jstopics/no-such-topic.js")).isEqualTo(DocumentationLookup.NotFound)
	}

	// The path is the page's: WebServer quotes it in its "Corrupt database" answer, so a bug report
	// carries a query that returns the duplicated rows, not the jstopics path, which has none.
	@Test
	fun `a duplicated page row is reported as ambiguous, under the page's path`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(pageRows = 2)

		val result = source().lookupRequestPath("i/jstopics/debug-enable.js")

		assertThat(result.lookup).isEqualTo(DocumentationLookup.Ambiguous(2))
		assertThat(result.queriedPath).isEqualTo("i/debug-enable.html")
	}

	// Every shipped page is Brotli-compressed: bytes marked brotli that are not fail the decode,
	// where joining them as they are would have parsed as JSON and rendered. A successful decode
	// needs brotli4j's desktop native, which only :app's tests load: see BrotliContentSourceTest.
	@Test
	fun `a page marked brotli is decoded before it is rendered`() {
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns jsTopicDatabase(pageCompression = "brotli")

		assertThat(jsTopic("i/jstopics/debug-enable.js")).isInstanceOf(DocumentationLookup.Failed::class.java)
	}

	@Test
	fun `a page split across rows is read whole before it is rendered`() {
		val json = """{"hmTitle": "Enable the debugger", "pad": "${"x".repeat(DocumentationContentSource.CONTENT_CHUNK_SIZE)}"}"""
		val bytes = json.toByteArray()
		val first = bytes.copyOfRange(0, DocumentationContentSource.CONTENT_CHUNK_SIZE)
		val rest = bytes.copyOfRange(DocumentationContentSource.CONTENT_CHUNK_SIZE, bytes.size)
		val database = jsTopicDatabase(pageBytes = first)
		every { database.rawQuery(match { it.startsWith("SELECT content FROM Content") }, arrayOf("i/debug-enable.html-1")) } returns
			mockk(relaxed = true) {
				every { moveToFirst() } returns true
				every { getBlob(0) } returns rest
			}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = jsTopic("i/jstopics/debug-enable.js") as DocumentationLookup.Found

		assertThat(lookup.content.bytes.toString(Charsets.UTF_8)).isEqualTo("""hmLoadTopic({hmTitle:"Enable the debugger"});""")
	}

	@Test
	fun `a miss outside jstopics is not looked up as a page`() {
		val database = jsTopicDatabase()
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(jsTopic("i/js/debug-enable.js")).isEqualTo(DocumentationLookup.NotFound)
		assertThat(jsTopic("i/jstopics/sub/debug-enable.js")).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 0) { database.rawQuery(match { it.contains("FROM   Content") }, match { it[0].endsWith(".html") }) }
	}

	/** The lookup both transports make for a request path. */
	private fun jsTopic(path: String) = source().lookupRequestPath(path).lookup

	/**
	 * A database whose [page] row is templated with [pageTemplateId], named [pageTemplate], and
	 * holds a topic's JSON; [storedCopies] are stored jstopics rows by path; [jsTopicTemplate] is
	 * the `helpmanual-jstopic.peb` body, if the database has one. Every other Content path misses.
	 */
	private fun jsTopicDatabase(
		page: String = "i/debug-enable.html",
		pageTemplateId: Int = 5,
		pageTemplate: String = "helpmanual-topic.peb",
		pageRows: Int = 1,
		pageCompression: String = "none",
		pageBytes: ByteArray = """{"hmTitle": "Enable the debugger"}""".toByteArray(),
		jsTopicTemplate: String? = """hmLoadTopic({hmTitle:"{{ hmTitle }}"});""",
		storedCopies: Map<String, String> = emptyMap(),
	): SQLiteDatabase =
		mockk<SQLiteDatabase>(relaxed = true) {
			every { rawQuery(match { it.contains("FROM   Content") }, any()) } answers { missingRowCursor() }
			every { rawQuery(match { it.contains("FROM   Content") }, arrayOf(page)) } answers {
				contentCursor(bytes = pageBytes, compression = pageCompression, templateId = pageTemplateId, rowCount = pageRows)
			}
			for ((path, body) in storedCopies) {
				every { rawQuery(match { it.contains("FROM   Content") }, arrayOf(path)) } answers {
					contentCursor(bytes = body.toByteArray(), mimeType = "text/javascript")
				}
			}
			every { rawQuery(match { it.contains("WHERE id = ?") }, arrayOf(pageTemplateId.toString())) } answers {
				mockk(relaxed = true) {
					every { count } returns 1
					every { moveToFirst() } returns true
					every { getString(0) } returns pageTemplate
				}
			}
			// One cursor answers both the loader's existence count and its read of the body.
			every { rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("helpmanual-jstopic.peb")) } answers {
				if (jsTopicTemplate == null) {
					missingRowCursor()
				} else {
					mockk(relaxed = true) {
						every { count } returns 1
						every { moveToFirst() } returns true
						every { getInt(0) } returns 1
						every { getBlob(0) } returns jsTopicTemplate.toByteArray()
					}
				}
			}
		}

	@Test
	fun `a newer debug database is swapped in, and the generation says so`() {
		val installed = database(contentCursor(bytes = "installed".toByteArray()))
		val debug = database(contentCursor(bytes = "debug".toByteArray()))
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } returns debug

		// Zero interval: the rate limit on the stat is not what this test is about.
		val source = source(debugCheckIntervalMs = 0)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("installed")
		val generationBefore = source.generation

		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("debug")
		assertThat(source.generation).isGreaterThan(generationBefore)
		verify { installed.close() }
	}

	@Test
	fun `a debug-database swap drops the compiled templates, so pages render from the new database`() {
		val installed = templatedDatabase("page.peb" to "Hello {{ who }}!")
		val debug = templatedDatabase("page.peb" to "Goodbye {{ who }}!")
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } returns debug

		val source = source(debugCheckIntervalMs = 0)

		// Compiles and caches the installed database's template.
		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Hello Kotlin!")

		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		// Same template id in the new database: only a cleared cache recompiles it from there.
		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Goodbye Kotlin!")
	}

	// ADFA-3305: from documentation version 3 every template is Brotli-compressed; below it they are
	// plain UTF-8, and still read that way, since an app update never replaces the installed file.
	// The decode here reverses the bytes, so a test can tell whether a template went through it.
	@Test
	fun `a database below version 3 has its templates read as plain text, without the decode`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!", declaredMajorVersion = 2)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversing).lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8)).isEqualTo("Hello Kotlin!")
	}

	@Test
	fun `a database declaring no version is read the same way`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!", declaredMajorVersion = null)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversing).lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8)).isEqualTo("Hello Kotlin!")
	}

	@Test
	fun `a version 3 database has its templates decoded`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!".reversed())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversing).lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8)).isEqualTo("Hello Kotlin!")
	}

	// Most real templates hold non-ASCII text, U+00A0 above all. Compared as the page's bytes, so a
	// template read in any charset but UTF-8, plain or decoded, fails here.
	@Test
	fun `a version 2 template's non-ASCII text renders as UTF-8`() {
		val database = templatedDatabase("page.peb" to "$NON_ASCII {{ who }}", declaredMajorVersion = 2)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversing).lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes)
			.isEqualTo("$NON_ASCII Kotlin".toByteArray(Charsets.UTF_8))
	}

	@Test
	fun `a version 3 template's non-ASCII text renders as UTF-8`() {
		val database = templatedDatabase("page.peb" to "$NON_ASCII {{ who }}".reversed())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversingChars).lookup("k/html/basic-syntax.html")

		assertThat((lookup as DocumentationLookup.Found).content.bytes)
			.isEqualTo("$NON_ASCII Kotlin".toByteArray(Charsets.UTF_8))
	}

	// Never rendered as whatever the bytes happen to be: the page fails, naming the template.
	@Test
	fun `a version 3 template that does not decode fails its page, naming the template`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = { _, _ -> throw IOException("Brotli decoder failed") }).lookup("p")

		assertThat(lookup).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((lookup as DocumentationLookup.Failed).cause).isInstanceOf(TemplateRenderException::class.java)
		assertThat(lookup.cause).hasMessageThat().isEqualTo("Cannot decode template 'page.peb'")
	}

	// The version is read before the engine runs. Read inside the loader instead, a database error
	// would arrive as a template that does not decode -- the wrong diagnosis, and a template failure,
	// whose message both transports send.
	@Test
	fun `a failure to read the version is reported as itself, not as a template that does not decode`() {
		val database = templatedDatabase("page.peb" to "Hello {{ who }}!")
		every { database.rawQuery(match { it.contains("FROM   DocumentationDatabaseVersion") }, any()) } throws
			SQLiteException("disk I/O error (code 10)")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val lookup = source(decode = reversing).lookup("p") as DocumentationLookup.Failed

		assertThat(lookup.cause).isInstanceOf(SQLiteException::class.java)
	}

	@Test
	fun `a swap from a version 2 file to a version 3 file decodes the new one's templates`() {
		val installed = templatedDatabase("page.peb" to "Hello {{ who }}!", declaredMajorVersion = 2)
		val debug = templatedDatabase("page.peb" to "Goodbye {{ who }}!".reversed())
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } returns debug
		val source = source(debugCheckIntervalMs = 0, decode = reversing)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Hello Kotlin!")

		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Goodbye Kotlin!")
	}

	@Test
	fun `a swap from a version 3 file to a version 2 file reads the new one's templates as plain text`() {
		val installed = templatedDatabase("page.peb" to "Hello {{ who }}!".reversed())
		val debug = templatedDatabase("page.peb" to "Goodbye {{ who }}!", declaredMajorVersion = 2)
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } returns debug
		val source = source(debugCheckIntervalMs = 0, decode = reversing)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Hello Kotlin!")

		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("Goodbye Kotlin!")
	}

	/**
	 * A database whose single Content row is templated with id 7, and whose `Templates` rows are
	 * [templates] as name-to-body pairs. Template id 7 is the first pair; the rest are reachable
	 * only by name, which is how one template references another. It declares
	 * [declaredMajorVersion], by default 3, the first whose templates this build reads.
	 */
	private fun templatedDatabase(
		vararg templates: Pair<String, String>,
		declaredMajorVersion: Int? = 3,
	): SQLiteDatabase =
		mockk<SQLiteDatabase>(relaxed = true) {
			declaresMajorVersion(declaredMajorVersion)
			every { rawQuery(match { it.contains("FROM   Content") }, any()) } returns
				contentCursor(bytes = """{"who": "Kotlin"}""".toByteArray(), templateId = 7)
			every { rawQuery(match { it.contains("WHERE id = ?") }, arrayOf("7")) } returns
				mockk(relaxed = true) {
					every { count } returns 1
					every { moveToFirst() } returns true
					every { getString(0) } returns templates.first().first
				}
			every { rawQuery(match { it.contains("WHERE name = ?") }, any()) } answers
				{
					val name = (secondArg<Array<String>>())[0]
					val body = templates.toMap()[name] ?: return@answers missingRowCursor()
					mockk(relaxed = true) {
						every { count } returns 1
						every { moveToFirst() } returns true
						every { getBlob(0) } returns body.toByteArray()
					}
				}
		}

	/** A cursor over no rows, for a `Templates` name or id that the database does not have. */
	private fun missingRowCursor() =
		mockk<Cursor>(relaxed = true) {
			every { count } returns 0
			every { moveToFirst() } returns false
		}

	@Test
	fun `a debug database that will not open leaves the installed one serving`() {
		val installed = database(contentCursor(bytes = "installed".toByteArray()))
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } throws IllegalStateException("corrupt")

		val source = source(debugCheckIntervalMs = 0)
		source.lookup("p")
		val generationBefore = source.generation

		debugFile.writeText("corrupt")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("installed")
		assertThat(source.generation).isEqualTo(generationBefore)
		verify(exactly = 0) { installed.close() }
	}

	@Test
	fun `a failed debug swap is not retried until the file changes again`() {
		val installed = database(contentCursor())
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns installed
		every { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) } throws IllegalStateException("corrupt")

		val source = source(debugCheckIntervalMs = 0)
		debugFile.writeText("corrupt")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		repeat(3) { source.lookup("p") }

		verify(exactly = 1) { SQLiteDatabase.openDatabase(debugFile.absolutePath, isNull(), any()) }
	}

	// The installers rewrite Environment.DOC_DB in place, so a handle cached for the process's life
	// has to notice the file changing underneath it and reopen (ADFA-5176 review).
	@Test
	fun `an installed database rewritten in place is reopened, and the generation says so`() {
		val before = database(contentCursor(bytes = "before".toByteArray()))
		val after = database(contentCursor(bytes = "after".toByteArray()))
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returnsMany listOf(before, after)

		val source = source(debugCheckIntervalMs = 0)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("before")
		val generationBefore = source.generation

		installedFile.writeText("rewritten")
		installedFile.setLastModified(installedFile.lastModified() + 60_000)

		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("after")
		assertThat(source.generation).isGreaterThan(generationBefore)
		verify { before.close() }
	}

	@Test
	fun `a failed installed-database reopen is not retried until the file changes again`() {
		val before = database(contentCursor(bytes = "before".toByteArray()))
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returns before

		val source = source(debugCheckIntervalMs = 0)
		source.lookup("p")

		// The rewrite is detected but the reopen fails, as it would mid-install.
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } throws IllegalStateException("mid-install")
		installedFile.writeText("rewritten")
		installedFile.setLastModified(installedFile.lastModified() + 60_000)

		repeat(3) { source.lookup("p") }

		// One initial open plus exactly one failed reopen attempt; the old handle keeps serving.
		verify(exactly = 2) { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) }
		assertThat((source.lookup("p") as DocumentationLookup.Found).content.bytes.toString(Charsets.UTF_8))
			.isEqualTo("before")
	}

	// The rewrite lands after the read took the file's state and primed the old file's dictionary,
	// and before the row's query: the row is the new file's. Decoded with the old dictionary, it can
	// come out as other bytes without failing (see BrotliDictionaryCodec.decompress), so that decode
	// must not be served: the page is read again from the new state. The rewrite check is a minute
	// off, but a read that saw the file change runs it before reading again, so the handle is
	// reopened in between. In a rollback-journal file, a plugin's commit moves the file the same way
	// and is read again the same way.
	@Test
	fun `a brotli row read across a rewrite in place is read again rather than decoded with the old file's dictionary`() {
		assertBrotliRowReadAcrossRewrite(declaredMajorVersion = 3)
	}

	// The same row in a version 4 file, which has no block item and so is decoded as its own content.
	@Test
	fun `a version 4 brotli row with no block item read across a rewrite in place is read again the same way`() {
		assertBrotliRowReadAcrossRewrite(declaredMajorVersion = 4)
	}

	private fun assertBrotliRowReadAcrossRewrite(declaredMajorVersion: Int) {
		decodesBrotliAsStored()
		val old =
			database(
				contentCursor(bytes = "old page".toByteArray(), compression = "brotli"),
				declaredMajorVersion,
				dictionary = "old-file-dictionary".toByteArray(),
			)
		val new =
			database(
				contentCursor(bytes = "new page".toByteArray(), compression = "brotli"),
				declaredMajorVersion,
				dictionary = "new-file-dictionary".toByteArray(),
			)
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			rewrittenInPlace(old, new) { it.contains("FROM   Content") }
		val source = source(debugCheckIntervalMs = 60_000)

		// The second attempt takes the new state, so it loads the new file's dictionary for the new row.
		assertThat(text(source.lookup("a/page.html"))).isEqualTo("new page")
		verify(exactly = 2) { new.rawQuery(match { it.contains("FROM   Content") }, any()) }
		verify(exactly = 1) { old.rawQuery(match { it.contains("SELECT data FROM CompressionDictionary") }, null) }
		verify(exactly = 1) { new.rawQuery(match { it.contains("SELECT data FROM CompressionDictionary") }, null) }
		verify(exactly = 2) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The template's row is read before the rewrite and decoded after it, so the row and the decode
	// may be from different files. The attempt fails, and the page is read again, loading the
	// template again. That the failed load is not cached is DatabaseTemplateLoaderTest's to show.
	@Test
	fun `a template read across a rewrite in place fails its attempt, and its page is read again`() {
		val stored = "Hello {{ who }}!".reversed()
		val database = templatedDatabase("page.peb" to stored)
		var rewritten = false
		every { database.rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("page.peb")) } answers {
			mockk(relaxed = true) {
				every { count } returns 1
				every { moveToFirst() } returns true
				every { getBlob(0) } returns stored.toByteArray()
				// Closed once its row is read, and before the loader decodes it.
				every { close() } answers {
					if (!rewritten) rewriteInstalledFile()
					rewritten = true
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source(debugCheckIntervalMs = 60_000, decode = reversing)

		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Hello Kotlin!")
		// Once per attempt.
		verify(exactly = 2) { database.rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("page.peb")) }
	}

	// The rewrite lands after the page's row is read and decoded, as its template's name is looked
	// up, so before the loader takes the file's state. The loader then sees no change during its own
	// read and hands the engine the new file's template, which would render the old file's context
	// without an error.
	@Test
	fun `a page whose template is first loaded after a rewrite in place is read again rather than mixing the two files`() {
		val old = templatedDatabase("page.peb" to "Hello {{ who }}!")
		val new = templatedDatabase("page.peb" to "Goodbye {{ who }}!")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			rewrittenInPlace(old, new) { it.contains("WHERE id = ?") }
		val source = source(debugCheckIntervalMs = 60_000)

		// The second attempt starts from the new state, and the template compiled is the new file's.
		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Goodbye Kotlin!")
		verify(exactly = 1) { old.rawQuery(match { it.contains("FROM   Content") }, any()) }
		verify(exactly = 1) { new.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	// The page's template was compiled from the old file by an earlier page, and the rewrite lands
	// as this page's row is read. Read again with the old file's compiled template, the new file's
	// page would render with it: the reopen before the second attempt drops it.
	@Test
	fun `a page read again after a rewrite in place renders with the new file's template, not the old one's compiled copy`() {
		val old = templatedDatabase("page.peb" to "Hello {{ who }}!")
		val new = templatedDatabase("page.peb" to "Goodbye {{ who }}!")
		var contentQueries = 0
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			rewrittenInPlace(old, new) { it.contains("FROM   Content") && ++contentQueries == 2 }
		val source = source(debugCheckIntervalMs = 60_000)
		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Hello Kotlin!")

		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Goodbye Kotlin!")
		verify(exactly = 2) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The rewrite makes the read fail rather than read wrong: here a block the new file does not
	// have. The change may be why it failed, so the page is read again, and the second attempt
	// serves it.
	@Test
	fun `a read that fails while the file changes is read again rather than failed`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			if (++contentQueries == 1) {
				rewriteInstalledFile()
				throw IllegalStateException("No content block 7 for 'a/page.html'")
			}
			contentCursor(bytes = "page".toByteArray())
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(text(source(debugCheckIntervalMs = 60_000).lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(2)
	}

	// A miss while the file changes may be the change's doing: the old file's row, not yet in the
	// new one. It is read again rather than answered not found.
	@Test
	fun `a miss while the file changes is read again rather than answered not found`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			if (++contentQueries == 1) {
				rewriteInstalledFile()
				contentCursor(rowCount = 0)
			} else {
				contentCursor(bytes = "page".toByteArray())
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(text(source(debugCheckIntervalMs = 60_000).lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(2)
	}

	// As above, but the reopen before the second attempt fails, as it can mid-copy, and the old
	// handle reads on. The old file's compiled template is dropped anyway.
	@Test
	fun `a page read again when the reopen fails still drops the old file's compiled template`() {
		val old = templatedDatabase("page.peb" to "Hello {{ who }}!")
		val new = templatedDatabase("page.peb" to "Goodbye {{ who }}!")
		var contentQueries = 0
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns
			rewrittenInPlace(old, new) { it.contains("FROM   Content") && ++contentQueries == 2 } andThenThrows
			IllegalStateException("mid-copy")
		val source = source(debugCheckIntervalMs = 60_000)
		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Hello Kotlin!")

		assertThat(text(source.lookup("k/html/basic-syntax.html"))).isEqualTo("Goodbye Kotlin!")
		verify(exactly = 2) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The reopen before the second attempt fails, mid-copy, so it reads the old handle, which now
	// reads a file it was not opened on. The copy pauses, so the file does not move during that
	// attempt, and its read fails: that is the change's doing too, and the page is read again.
	@Test
	fun `a read that fails on the old handle after the reopen failed is read again rather than failed`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			when (++contentQueries) {
				1 -> {
					rewriteInstalledFile()
					contentCursor(bytes = "page".toByteArray())
				}

				2 -> {
					throw IllegalStateException("database disk image is malformed")
				}

				else -> {
					contentCursor(bytes = "page".toByteArray())
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database andThenThrows
			IllegalStateException("mid-copy")

		assertThat(text(source(debugCheckIntervalMs = 60_000).lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(3)
	}

	// The same for a miss: the old handle may not find a row the new file has.
	@Test
	fun `a miss on the old handle after the reopen failed is read again rather than answered not found`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			when (++contentQueries) {
				1 -> {
					rewriteInstalledFile()
					contentCursor(bytes = "page".toByteArray())
				}

				2 -> {
					contentCursor(rowCount = 0)
				}

				else -> {
					contentCursor(bytes = "page".toByteArray())
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database andThenThrows
			IllegalStateException("mid-copy")

		assertThat(text(source(debugCheckIntervalMs = 60_000).lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(3)
	}

	// On a device the reopen succeeds mid-copy, since a read-only open reads nothing from the file.
	// The new handle then reads the part-copied file, and if the copy pauses, the file does not move
	// during the second attempt either. Its miss is read again.
	@Test
	fun `a miss on a handle reopened mid-copy is read again rather than answered not found`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			when (++contentQueries) {
				1 -> {
					rewriteInstalledFile()
					contentCursor(bytes = "page".toByteArray())
				}

				2 -> {
					contentCursor(rowCount = 0)
				}

				else -> {
					contentCursor(bytes = "page".toByteArray())
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source(debugCheckIntervalMs = 60_000)

		assertThat(text(source.lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(3)
		assertThat(source.generation).isEqualTo(2)
	}

	// The same for a failure on that handle.
	@Test
	fun `a read that fails on a handle reopened mid-copy is read again rather than failed`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			when (++contentQueries) {
				1 -> {
					rewriteInstalledFile()
					contentCursor(bytes = "page".toByteArray())
				}

				2 -> {
					throw IllegalStateException("database disk image is malformed")
				}

				else -> {
					contentCursor(bytes = "page".toByteArray())
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source(debugCheckIntervalMs = 60_000)

		assertThat(text(source.lookup("a/page.html"))).isEqualTo("page")
		assertThat(contentQueries).isEqualTo(3)
		assertThat(source.generation).isEqualTo(2)
	}

	// The last attempt's answer stands: a page that is really missing is still not found, after two
	// more reads.
	@Test
	fun `a page that is really missing is answered not found after the file changed during its read`() {
		val database = database(contentCursor(rowCount = 0))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			if (++contentQueries == 1) rewriteInstalledFile()
			contentCursor(rowCount = 0)
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		assertThat(source(debugCheckIntervalMs = 60_000).lookup("a/page.html")).isEqualTo(DocumentationLookup.NotFound)
		assertThat(contentQueries).isEqualTo(3)
	}

	// Only within the read that saw the change: the next read, on a handle whose reopen failed,
	// answers its miss as before.
	@Test
	fun `a miss in the read after one whose reopen failed is answered not found`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		var contentQueries = 0
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			when (++contentQueries) {
				1 -> {
					rewriteInstalledFile()
					contentCursor(bytes = "page".toByteArray())
				}

				2 -> {
					contentCursor(bytes = "page".toByteArray())
				}

				else -> {
					contentCursor(rowCount = 0)
				}
			}
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database andThenThrows
			IllegalStateException("mid-copy")
		val source = source(debugCheckIntervalMs = 60_000)
		assertThat(text(source.lookup("a/page.html"))).isEqualTo("page")

		assertThat(source.lookup("b/page.html")).isEqualTo(DocumentationLookup.NotFound)
		assertThat(contentQueries).isEqualTo(3)
	}

	// Only after a change in the same read: a miss on a handle the file moved under before the read
	// is a miss, as before. The next swap check reopens it.
	@Test
	fun `a miss on a handle the file moved under before the read is answered not found`() {
		val database = database(contentCursor(rowCount = 0))
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database andThenThrows
			IllegalStateException("mid-copy")
		val source = source(debugCheckIntervalMs = 60_000)
		assertThat(source.lookup("a/page.html")).isEqualTo(DocumentationLookup.NotFound)

		rewriteInstalledFile()

		assertThat(source.lookup("a/page.html")).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 2) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	// An installer's copy moves the file with every write until it ends. A page whose every attempt
	// spans a move fails, naming the page, after three attempts.
	@Test
	fun `a page whose file changes during every attempt fails after three attempts`() {
		val database = database(contentCursor(bytes = "page".toByteArray()))
		every { database.rawQuery(match { it.contains("FROM   Content") }, any()) } answers {
			rewriteInstalledFile()
			contentCursor(bytes = "page".toByteArray())
		}
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		val source = source(debugCheckIntervalMs = 60_000)

		val failed = source.lookup("a/page.html")

		assertThat(failed).isInstanceOf(DocumentationLookup.Failed::class.java)
		assertThat((failed as DocumentationLookup.Failed).cause)
			.hasMessageThat()
			.isEqualTo("The documentation database changed while 'a/page.html' was read")
		verify(exactly = 3) { database.rawQuery(match { it.contains("FROM   Content") }, any()) }
	}

	// The same for a template rendered by name: the bookshelf's payload is built from the database,
	// and a change while it is built renders it again.
	@Test
	fun `a template rendered by name across a change to the file is rendered again`() {
		val database = templatedDatabase("bookshelf" to "Books for {{ who }}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		var payloads = 0

		val rendered =
			source(debugCheckIntervalMs = 60_000).renderNamedTemplate("bookshelf", "/bookshelf") {
				if (payloads++ == 0) rewriteInstalledFile()
				"""{"who": "Kotlin"}""".toByteArray()
			}

		assertThat(rendered.toString(Charsets.UTF_8)).isEqualTo("Books for Kotlin")
		assertThat(payloads).isEqualTo(2)
	}

	// A payload that fails while the file changes is built again with the page, as a read is.
	@Test
	fun `a template rendered by name whose payload fails while the file changes is rendered again`() {
		val database = templatedDatabase("bookshelf" to "Books for {{ who }}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		var payloads = 0

		val rendered =
			source(debugCheckIntervalMs = 60_000).renderNamedTemplate("bookshelf", "/bookshelf") {
				if (payloads++ == 0) {
					rewriteInstalledFile()
					throw IllegalStateException("no such table: Bookshelf")
				}
				"""{"who": "Kotlin"}""".toByteArray()
			}

		assertThat(rendered.toString(Charsets.UTF_8)).isEqualTo("Books for Kotlin")
		assertThat(payloads).isEqualTo(2)
	}

	// After a change, a payload that fails while the file holds still is built again too.
	@Test
	fun `a template rendered by name whose payload fails after the file changed is rendered again`() {
		val database = templatedDatabase("bookshelf" to "Books for {{ who }}")
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		var payloads = 0

		val rendered =
			source(debugCheckIntervalMs = 60_000).renderNamedTemplate("bookshelf", "/bookshelf") {
				when (payloads++) {
					0 -> rewriteInstalledFile()
					1 -> throw IllegalStateException("no such table: Bookshelf")
				}
				"""{"who": "Kotlin"}""".toByteArray()
			}

		assertThat(rendered.toString(Charsets.UTF_8)).isEqualTo("Books for Kotlin")
		assertThat(payloads).isEqualTo(3)
	}

	/** An installer's rewrite of the installed file in place, which moves its length and modification time. */
	private fun rewriteInstalledFile() {
		installedFile.writeText("rewritten in place")
		installedFile.setLastModified(installedFile.lastModified() + 60_000)
	}

	/**
	 * The installed file's one handle, reading [before] until the first query [rewritesOn] matches,
	 * and [after] from that query on: the file is rewritten in place just before that query runs.
	 */
	private fun rewrittenInPlace(
		before: SQLiteDatabase,
		after: SQLiteDatabase,
		rewritesOn: (String) -> Boolean,
	): SQLiteDatabase {
		var current = before
		return mockk(relaxed = true) {
			every { rawQuery(any(), any()) } answers {
				val sql = firstArg<String>()
				if (current !== after && rewritesOn(sql)) {
					rewriteInstalledFile()
					current = after
				}
				current.rawQuery(sql, secondArg<Array<String>?>())
			}
		}
	}

	/** Brotli rows decode to their stored bytes, whatever the dictionary: :common's tests have no brotli4j native. */
	private fun decodesBrotliAsStored() {
		mockkConstructor(BrotliDictionaryCodec::class)
		every { anyConstructed<BrotliDictionaryCodec>().decompress(any()) } answers
			{ firstArg<InputStream>().use { it.readBytes() } }
	}

	@Test
	fun `withDatabase runs against the open database`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val seen = source().withDatabase { it }

		assertThat(seen).isSameInstanceAs(database)
	}

	@Test
	fun `close closes the handle, and closing twice is harmless`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source()
		source.lookup("p")
		source.close()
		source.close()

		verify(exactly = 1) { database.close() }
	}

	// close() is terminal: a straggler call afterwards must not reopen a handle that nothing will
	// ever close again.
	@Test
	fun `a lookup after close reports not found instead of reopening`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source()
		source.lookup("p")
		source.close()

		assertThat(source.lookup("p")).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	@Test
	fun `withDatabase after close throws instead of reopening`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source()
		source.lookup("p")
		source.close()

		assertThrows(IllegalStateException::class.java) { source.withDatabase { } }
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// refreshDatabase() used to fall through to the swap check after close(), and a newer debug
	// database then reached switchToDatabase(), which reopened a handle nothing would ever close.
	@Test
	fun `refreshDatabase after close leaves a newer debug database alone instead of reopening`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source(debugCheckIntervalMs = 0)
		source.lookup("p")
		source.close()

		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)

		source.refreshDatabase()

		assertThat(source.lookup("p")).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// Same hole, other branch: the installed file rewritten after close() must not be reopened.
	@Test
	fun `refreshDatabase after close leaves a rewritten installed database alone instead of reopening`() {
		val database = database(contentCursor())
		every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database

		val source = source(debugCheckIntervalMs = 0)
		source.lookup("p")
		source.close()

		installedFile.writeText("rewritten")
		installedFile.setLastModified(installedFile.lastModified() + 60_000)

		source.refreshDatabase()

		assertThat(source.lookup("p")).isEqualTo(DocumentationLookup.NotFound)
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	private companion object {
		// A no-break space (in Latin-1) and an em dash and an ellipsis (outside it), as real templates hold.
		const val NON_ASCII = "a b — c…"
	}
}
