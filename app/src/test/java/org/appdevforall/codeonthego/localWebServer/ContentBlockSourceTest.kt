package org.appdevforall.codeonthego.localWebServer

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.encoder.Encoder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.appdevforall.codeonthego.documentation.DocumentationContent
import org.appdevforall.codeonthego.documentation.DocumentationContentSource
import org.appdevforall.codeonthego.documentation.DocumentationLookup
import org.appdevforall.codeonthego.documentation.TemplateRenderException
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.utils.BrotliDictionaryCodec
import org.appdevforall.codeonthego.utils.toDirectByteBuffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.slf4j.event.Level
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Pages stored in content blocks (ADFA-6683, documentation version 4), read through
 * [DocumentationContentSource] with the real decoder: `:common`'s tests have no brotli4j native
 * (see common/build.gradle.kts). The slice and the cache's own rules are covered there, by
 * ContentBlocksTest, and the version gate's choice of query by DocumentationContentSourceTest.
 *
 * The database is a mock that tells the two content queries apart: the one joining
 * ContentBlockItems, which a version 4 database gets, and the original one.
 */
class ContentBlockSourceTest {
	@get:Rule
	val folder = TemporaryFolder()

	private lateinit var installedFile: File
	private lateinit var debugFile: File

	@Before
	fun setUp() {
		installedFile = folder.newFile("documentation.db")
		debugFile = File(folder.root, "debug-documentation.db")
		mockkStatic(SQLiteDatabase::class)
	}

	@After
	fun tearDown() {
		unmockkAll()
	}

	// Non-ASCII first, so the next item's offset counts UTF-8 bytes, not characters.
	@Test
	fun `an untemplated j page is served from its slice as it is`() {
		opens(database(blocks = mapOf(2L to listOf(Item("j/x.html", NON_ASCII), Item("j/y.html", "<p>Y</p>")))))

		assertEquals("<p>Y</p>", text(found("j/y.html")))
		assertEquals(NON_ASCII, text(found("j/x.html")))
		assertEquals("text/html", found("j/x.html").mimeType)
	}

	@Test
	fun `templated a and k pages render through their compressed template from their slices`() {
		opens(
			database(
				blocks =
					mapOf(
						1L to listOf(page("a/one.html", "One"), page("a/two.html", "Two")),
						2L to listOf(page("k/one.html", "Kotlin one"), page("k/two.html", "Kotlin two")),
					),
			),
		)
		val source = source()

		assertEquals("<h1>Two</h1>", text(found("a/two.html", source)))
		assertEquals("<h1>One</h1>", text(found("a/one.html", source)))
		assertEquals("<h1>Kotlin two</h1>", text(found("k/two.html", source)))
	}

	@Test
	fun `an i page and its jstopics file both render from the page's slice`() {
		val topic = Item("i/debug-enable.html", """{"hmTitle": "Enable the debugger"}""", templateId = HM_TOPIC_ID)
		opens(database(blocks = mapOf(1L to listOf(Item("i/other.html", "<p>Other</p>"), topic))))
		val source = source()

		assertEquals("<h1>Enable the debugger</h1>", text(found("i/debug-enable.html", source)))
		val jsTopic = found("i/jstopics/debug-enable.js", source)
		assertEquals("""hmLoadTopic({hmTitle:"Enable the debugger"});""", text(jsTopic))
		assertEquals("text/javascript", jsTopic.mimeType)
	}

	// The last two sets: every Brotli row under a/devsite/ and under i/, templated or not.
	@Test
	fun `untemplated a devsite and i rows are served from their slices`() {
		opens(
			database(
				blocks =
					mapOf(
						4L to listOf(Item("a/devsite/style.css", "body{}"), Item("a/devsite/page.html", "<p>Devsite</p>")),
						5L to listOf(Item("i/script.js", "var x;"), Item("i/plain.html", "<p>Plain</p>")),
					),
			),
		)
		val source = source()

		assertEquals("<p>Devsite</p>", text(found("a/devsite/page.html", source)))
		assertEquals("body{}", text(found("a/devsite/style.css", source)))
		assertEquals("<p>Plain</p>", text(found("i/plain.html", source)))
		assertEquals("var x;", text(found("i/script.js", source)))
	}

	@Test
	fun `a row with no item in a version 4 database decodes its own content`() {
		opens(database(blocks = mapOf(1L to listOf(page("a/one.html", "One"))), unblocked = mapOf("i/topic.html" to "<p>Topic</p>")))

		assertEquals("<p>Topic</p>", text(found("i/topic.html")))
	}

	@Test
	fun `pages in one block decode it once, and later loads are cache hits`() {
		val db = database(blocks = mapOf(1L to listOf(page("a/one.html", "One"), page("a/two.html", "Two"))))
		opens(db)
		val source = source()

		assertEquals("<h1>One</h1>", text(found("a/one.html", source)))
		assertEquals("<h1>Two</h1>", text(found("a/two.html", source)))
		assertEquals("<h1>One</h1>", text(found("a/one.html", source)))

		verify(exactly = 1) { db.rawQuery(match { it.contains("FROM ContentBlocks") }, any()) }
	}

	// OfflineDocumentationTools keeps a block under 4 MiB decoded, but nothing here relies on that.
	@Test
	fun `a block over the cache budget is still served, and decoded again on the next load`() {
		val filler = "x".repeat(9 * 1024 * 1024)
		val items = listOf(Item("j/filler.html", filler), Item("j/x.html", "<p>X</p>"))
		val db = database(blocks = mapOf(1L to items), blockData = mapOf(1L to fastBrotli(filler + "<p>X</p>")))
		opens(db)
		val source = source()

		assertEquals("<p>X</p>", text(found("j/x.html", source)))
		assertEquals("<p>X</p>", text(found("j/x.html", source)))

		verify(exactly = 2) { db.rawQuery(match { it.contains("FROM ContentBlocks") }, any()) }
	}

	@Test
	fun `a block compressed against the database's dictionary decodes with it`() {
		val dictionary = "$SHARED interface companion object ".repeat(400)
		val html = "<p>$SHARED</p>".repeat(3)
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", html))), dictionary = dictionary))

		assertEquals(html, text(found("j/x.html")))
	}

	// A version 3 file whose rows hold their own content, as that version promises, and block tables
	// that hold other bytes for the same rows. The tables' presence changes nothing.
	@Test
	fun `a version 3 database reads every row's own content, even with the block tables present`() {
		val db =
			database(
				blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Block</p>", rowText = "<p>Row</p>"))),
				declaredMajorVersion = 3,
			)
		opens(db)

		assertEquals("<p>Row</p>", text(found("j/x.html")))
		verify(exactly = 0) { db.rawQuery(match { it.contains("ContentBlockItems") }, any()) }
		verify(exactly = 0) { db.rawQuery(match { it.contains("FROM ContentBlocks") }, any()) }
	}

	// Not read as a database with nothing blocked, which would serve every blocked row's empty content.
	@Test
	fun `a version 4 database without the block tables fails the page with SQLite's error`() {
		opens(
			database(
				blocks = mapOf(1L to listOf(Item("j/x.html", "<p>X</p>"))),
				unblocked = mapOf("j/y.html" to "<p>Y</p>"),
				hasBlockTables = false,
			),
		)
		val source = source()

		for (path in listOf("j/x.html", "j/y.html")) {
			val cause = failure(path, source)
			assertTrue(cause.toString(), cause is SQLiteException)
		}
	}

	@Test
	fun `a block that does not decode fails the page, naming the block and the path`() {
		// Compressed against a dictionary the database does not have, so it cannot decode.
		val data = codec("$SHARED interface companion object ".repeat(400)).compress("<p>$SHARED</p>".repeat(3).toByteArray())
		opens(database(blocks = mapOf(3L to listOf(Item("j/x.html", "<p>X</p>"))), blockData = mapOf(3L to data)))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IOException)
		assertEquals("Content block 3 does not decode, for path 'j/x.html'", cause.message)
	}

	@Test
	fun `a missing block fails the page`() {
		opens(database(blocks = mapOf(3L to listOf(Item("j/x.html", "<p>X</p>"))), missingBlocks = setOf(3L)))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("Content block 3 not found, for path 'j/x.html'", cause.message)
	}

	@Test
	fun `an item running past the end of its block fails the page`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>X</p>", length = 99)))))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
	}

	// Read as 0, a NULL length would slice an empty page out of the block.
	@Test
	fun `an item with no length fails the page rather than serving an empty one`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>X</p>", nullLength = true)))))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("ContentBlockItems row for 'j/x.html' in block 1 has no offset or length", cause.message)
	}

	// Narrowed to Int unchecked, 2^32 would wrap to 0 and serve the first item's bytes instead.
	@Test
	fun `an item past Int range fails the page rather than serving another item's bytes`() {
		val items = listOf(Item("j/x.html", "<p>X</p>"), Item("j/y.html", "<p>Y</p>", offset = 1L shl 32))
		opens(database(blocks = mapOf(1L to items)))

		val cause = failure("j/y.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
	}

	// A blocked row whose item is gone: its own content is empty. Never an empty 200.
	@Test
	fun `an empty Brotli row with no item in a version 4 database fails rather than serving an empty page`() {
		opens(database(unblocked = mapOf("j/x.html" to ""), emptyRows = setOf("j/x.html")))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("Content row 'j/x.html' is empty and has no ContentBlockItems row", cause.message)
	}

	// Version 4 empties a blocked row's content; a row with both is not what the file declares.
	@Test
	fun `a row with an item and content of its own in a version 4 database fails the page`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Block</p>", rowText = "<p>Row</p>")))))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("Content row 'j/x.html' has a ContentBlockItems row in block 1 and content of its own", cause.message)
	}

	// A NULL own content is not the empty one version 4 writes either.
	@Test
	fun `a row with an item and NULL content of its own in a version 4 database fails the page`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Block</p>", nullRow = true)))))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("Content row 'j/x.html' has a ContentBlockItems row in block 1 and NULL content", cause.message)
	}

	// Every blocked row is Brotli: an uncompressed row with an item is not what the file declares.
	@Test
	fun `an uncompressed row with an item in a version 4 database fails the page`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Block</p>", compression = "none")))))

		val cause = failure("j/x.html")

		assertTrue(cause.toString(), cause is IllegalStateException)
		assertEquals("Content row 'j/x.html' has a ContentBlockItems row in block 1 and is not Brotli", cause.message)
	}

	// SQLite keeps a value an INTEGER column cannot hold exactly, and getLong truncates it. Here that
	// reads the next block, a slice one byte on, or one byte too long: the wrong bytes, served.
	@Test
	fun `an item whose block id, offset or length is not an integer fails the page rather than serving the wrong bytes`() {
		for (column in 4..6) {
			opens(
				database(
					blocks =
						mapOf(
							1L to listOf(Item("j/x.html", "<p>X</p>", realColumn = column), Item("j/y.html", "<p>Y</p>")),
							2L to listOf(Item("j/z.html", "<p>Z</p>")),
						),
				),
			)

			val cause = failure("j/x.html")
			// The block as read: for a REAL block id, the truncated one.
			val block = if (column == 4) 2 else 1
			val expected = "ContentBlockItems row for 'j/x.html' in block $block has a block id, offset or length that is not an integer"

			assertTrue("column $column: $cause", cause is IllegalStateException)
			assertEquals("column $column", expected, cause.message)
		}
	}

	// Every gate is a floor: a later major is read as 4, blocks and all.
	@Test
	fun `a version 5 database serves its pages from their blocks`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>X</p>"))), declaredMajorVersion = 5))

		assertEquals("<p>X</p>", text(found("j/x.html")))
	}

	@Test
	fun `close drops the cached blocks`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>X</p>")))))
		val source = source()
		found("j/x.html", source)
		assertEquals(8L, source.cachedBlockBytes())

		source.close()

		assertEquals(0L, source.cachedBlockBytes())
	}

	// An installer rewrites the installed file in place, under the open handle, which then reads the
	// new file until the rewrite check reopens it: here, not for a minute. The new file's block 1 is
	// another block, and the old file's block 1 is still cached.
	@Test
	fun `a file rewritten in place before the rewrite check is not sliced from the old file's cached block`() {
		val file =
			RewrittenInPlace(
				database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>")))),
				database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>After</p>"), Item("j/y.html", "<p>Y</p>")))),
			)
		val source = DocumentationContentSource(installedFile, debugFile, 60_000)
		assertEquals("<p>Before</p>", text(found("j/x.html", source)))

		file.rewrite()

		assertEquals("<p>After</p>", text(found("j/x.html", source)))
		assertEquals("<p>Y</p>", text(found("j/y.html", source)))
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The rewrite lands between a row and its block, so the row is the old file's and the block the
	// new one's: no slice of the wrong block is served or cached. The page is read again, after a
	// reopen, and served from the new file.
	@Test
	fun `a file rewritten in place between a row and its block is read again from the new file`() {
		val new = database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>After</p>"), Item("j/y.html", "<p>Y</p>"))))
		RewrittenInPlace(
			database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>")))),
			new,
			rewriteOnBlockRead = true,
		)
		val source = DocumentationContentSource(installedFile, debugFile, 60_000)

		assertEquals("<p>After</p>", text(found("j/x.html", source)))
		verify(exactly = 2) { new.rawQuery(match { it.contains("FROM ContentBlocks") }, any()) }
		assertEquals("<p>After</p><p>Y</p>".length.toLong(), source.cachedBlockBytes())
		verify(exactly = 2) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The same, but the reopen fails, as it can mid-copy, so the cache is not cleared before the
	// second attempt: holding the new file's block alone shows the first attempt cached nothing.
	@Test
	fun `a block read across a rewrite in place is not cached, even when the reopen after fails`() {
		val new = database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>After</p>"), Item("j/y.html", "<p>Y</p>"))))
		RewrittenInPlace(
			database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>")))),
			new,
			rewriteOnBlockRead = true,
			reopenFails = true,
		)
		val source = DocumentationContentSource(installedFile, debugFile, 60_000)

		assertEquals("<p>After</p>", text(found("j/x.html", source)))
		verify(exactly = 2) { new.rawQuery(match { it.contains("FROM ContentBlocks") }, any()) }
		assertEquals("<p>After</p><p>Y</p>".length.toLong(), source.cachedBlockBytes())
		verify(exactly = 2) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	// The same, but the new file has a dictionary the old one lacks: decoded with the old file's
	// codec, its block fails to decode. That is the rewrite, not a broken block, so the page is read
	// again, and nothing is logged as an error.
	@Test
	fun `a block that fails to decode because the file was rewritten in place is read again from the new file`() {
		val after = "<li>$SHARED</li>".repeat(3)
		RewrittenInPlace(
			database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>")))),
			database(
				blocks = mapOf(1L to listOf(Item("j/x.html", after))),
				dictionary = "$SHARED sealed class data object val ".repeat(400),
			),
			rewriteOnBlockRead = true,
		)
		val source = DocumentationContentSource(installedFile, debugFile, 60_000)
		val errors = mutableListOf<String>()
		val sink = IdeLogRouter.ExternalSink { level, _, message, _ -> if (level == Level.ERROR) errors += message }
		IdeLogRouter.addSink(sink)
		val served =
			try {
				text(found("j/x.html", source))
			} finally {
				IdeLogRouter.removeSink(sink)
			}

		assertEquals(after, served)
		assertEquals(emptyList<String>(), errors)
	}

	// What the old file's version said is not the new file's either. Read as version 3, the new
	// file's blocked row would be decoded as its own content, which is empty.
	@Test
	fun `a file rewritten in place from version 3 to version 4 before the rewrite check serves the new file's blocks`() {
		assertServedAcrossRewrite(
			database(unblocked = mapOf("j/x.html" to "<p>Before</p>"), declaredMajorVersion = 3, hasBlockTables = false),
			database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>After</p>")))),
			before = mapOf("j/x.html" to "<p>Before</p>"),
			after = mapOf("j/x.html" to "<p>After</p>"),
		)
	}

	// Read as version 4, the new file would get the query joining tables it does not have.
	@Test
	fun `a file rewritten in place from version 4 to version 3 before the rewrite check serves the new file's rows`() {
		assertServedAcrossRewrite(
			database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>")))),
			database(unblocked = mapOf("j/x.html" to "<p>After</p>"), declaredMajorVersion = 3, hasBlockTables = false),
			before = mapOf("j/x.html" to "<p>Before</p>"),
			after = mapOf("j/x.html" to "<p>After</p>"),
		)
	}

	// Decoded against the old file's dictionary, the new file's pages fail or come out as other bytes.
	@Test
	fun `a file rewritten in place with another dictionary before the rewrite check decodes with the new one`() {
		val before = "<p>$SHARED</p>".repeat(3)
		val after = "<li>$SHARED</li>".repeat(3)
		assertServedAcrossRewrite(
			database(
				blocks = mapOf(1L to listOf(Item("j/x.html", before))),
				unblocked = mapOf("j/y.html" to before),
				dictionary = "$SHARED interface companion object ".repeat(400),
			),
			database(
				blocks = mapOf(1L to listOf(Item("j/x.html", after))),
				unblocked = mapOf("j/y.html" to after),
				dictionary = "$SHARED sealed class data object val ".repeat(400),
			),
			before = mapOf("j/x.html" to before, "j/y.html" to before),
			after = mapOf("j/x.html" to after, "j/y.html" to after),
		)
	}

	// Templates are compressed from version 3, so a template first compiled after the rewrite is
	// decoded by what the new file declares. One compiled before it is the old file's until the reopen.
	@Test
	fun `a file rewritten in place from version 2 to version 3 before the rewrite check decodes the new file's templates`() {
		assertServedAcrossRewrite(
			ownRowDatabase(page("a/one.html", "One"), declaredMajorVersion = 2),
			ownRowDatabase(topic("i/topic.html", "Topic"), declaredMajorVersion = 3),
			before = mapOf("a/one.html" to "<h1>One</h1>"),
			after = mapOf("i/topic.html" to "<h1>Topic</h1>"),
		)
	}

	@Test
	fun `a file rewritten in place from version 3 to version 2 before the rewrite check reads the new file's templates as plain text`() {
		assertServedAcrossRewrite(
			ownRowDatabase(page("a/one.html", "One"), declaredMajorVersion = 3),
			ownRowDatabase(topic("i/topic.html", "Topic"), declaredMajorVersion = 2),
			before = mapOf("a/one.html" to "<h1>One</h1>"),
			after = mapOf("i/topic.html" to "<h1>Topic</h1>"),
		)
	}

	/**
	 * Serves [before]'s pages from [old], then rewrites the file in place to [new] and serves
	 * [after]'s from it, through the same handle: the rewrite check is a minute off, as in
	 * production it can be up to a second.
	 */
	private fun assertServedAcrossRewrite(
		old: SQLiteDatabase,
		new: SQLiteDatabase,
		before: Map<String, String>,
		after: Map<String, String>,
	) {
		val file = RewrittenInPlace(old, new)
		val source = DocumentationContentSource(installedFile, debugFile, 60_000)
		for ((path, expected) in before) assertEquals(expected, text(found(path, source)))

		file.rewrite()

		for ((path, expected) in after) assertEquals(expected, text(found(path, source)))
		verify(exactly = 1) { SQLiteDatabase.openDatabase(any(), isNull(), any()) }
	}

	@Test
	fun `a swap between version 4 files with the same block ids serves the new blocks`() {
		opens(database(blocks = mapOf(1L to listOf(page("a/one.html", "Old")))), installedFile)
		opens(database(blocks = mapOf(1L to listOf(page("a/one.html", "New")))), debugFile)
		val source = source()
		assertEquals("<h1>Old</h1>", text(found("a/one.html", source)))

		swapToDebugDatabase()

		assertEquals("<h1>New</h1>", text(found("a/one.html", source)))
		// The new file's block alone: the swap dropped the old one.
		assertEquals("""{"title": "New"}""".length.toLong(), source.cachedBlockBytes())
	}

	@Test
	fun `a swap from a version 3 file to a version 4 file reads the new one's blocks`() {
		opens(database(unblocked = mapOf("j/x.html" to "<p>Old</p>"), declaredMajorVersion = 3, hasBlockTables = false), installedFile)
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>New</p>")))), debugFile)
		val source = source()
		assertEquals("<p>Old</p>", text(found("j/x.html", source)))

		swapToDebugDatabase()

		assertEquals("<p>New</p>", text(found("j/x.html", source)))
	}

	@Test
	fun `a swap from a version 4 file to a version 3 file reads the new one's rows`() {
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Old</p>")))), installedFile)
		opens(database(unblocked = mapOf("j/x.html" to "<p>New</p>"), declaredMajorVersion = 3, hasBlockTables = false), debugFile)
		val source = source()
		assertEquals("<p>Old</p>", text(found("j/x.html", source)))

		swapToDebugDatabase()

		assertEquals("<p>New</p>", text(found("j/x.html", source)))
	}

	// The installers rewrite the installed file in place; the reopen drops the old file's blocks too.
	@Test
	fun `a rewritten installed file is reopened with none of the old file's blocks`() {
		val before = database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Before</p>"))))
		val after = database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>After</p>"))))
		every { SQLiteDatabase.openDatabase(installedFile.absolutePath, isNull(), any()) } returnsMany listOf(before, after)
		val source = source()
		assertEquals("<p>Before</p>", text(found("j/x.html", source)))

		installedFile.writeText("rewritten")
		installedFile.setLastModified(installedFile.lastModified() + 60_000)

		assertEquals("<p>After</p>", text(found("j/x.html", source)))
		assertEquals("<p>After</p>".length.toLong(), source.cachedBlockBytes())
	}

	// The read holds the read lock from its query to the block's cache insert, and the swap waits on
	// the write lock, so the old database's block cannot be cached after the swap clears the cache.
	@Test
	fun `a swap waits for a block being decoded, so the old block is not cached after it`() {
		val decoding = CountDownLatch(1)
		val release = CountDownLatch(1)
		val onOldBlockRead = {
			decoding.countDown()
			check(release.await(10, TimeUnit.SECONDS)) { "never released" }
		}
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>Old</p>"))), onBlockRead = onOldBlockRead), installedFile)
		opens(database(blocks = mapOf(1L to listOf(Item("j/x.html", "<p>New</p>")))), debugFile)
		val source = source()
		val pool = Executors.newSingleThreadExecutor()
		try {
			val first = pool.submit<String> { text(found("j/x.html", source)) }
			assertTrue(decoding.await(10, TimeUnit.SECONDS))
			swapToDebugDatabase()

			var second: String? = null
			val reader = thread { second = text(found("j/x.html", source)) }
			// Until it is parked on the swap's write lock; without the lock, until it is done.
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
			while (reader.isAlive && reader.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
			assertTrue("the reader neither waited nor finished", !reader.isAlive || reader.state == Thread.State.WAITING)
			release.countDown()

			assertEquals("<p>Old</p>", first.get(10, TimeUnit.SECONDS))
			reader.join(10_000)
			assertEquals("<p>New</p>", second)
			assertEquals("<p>New</p>", text(found("j/x.html", source)))
			// The new block alone. The old one, cached after the swap, would be another entry under the
			// old file's state, which the lookups above would not have read.
			assertEquals("<p>New</p>".length.toLong(), source.cachedBlockBytes())
		} finally {
			release.countDown()
			pool.shutdownNow()
		}
	}

	// IdeLogger has debug on in every build, so a line per hit would reach logcat for most requests.
	@Test
	fun `a decode is logged at debug with its sizes and time, and a hit is not logged`() {
		opens(database(blocks = mapOf(4L to listOf(Item("j/x.html", "<p>X</p>"), Item("j/y.html", "<p>Y</p>")))))
		val lines = mutableListOf<Pair<Level, String>>()
		val sink = IdeLogRouter.ExternalSink { level, name, message, _ -> if (name == "DocBlocks") lines += level to message }
		IdeLogRouter.addSink(sink)
		try {
			val source = source()
			found("j/x.html", source)
			found("j/y.html", source)
		} finally {
			IdeLogRouter.removeSink(sink)
		}

		assertEquals(lines.toString(), 1, lines.size)
		val (decodeLevel, decode) = lines[0]
		assertEquals(Level.DEBUG, decodeLevel)
		val compressed = codec(null).compress("<p>X</p><p>Y</p>".toByteArray()).size
		assertTrue(decode, decode.startsWith("decode block=4 path=j/x.html compressed=$compressed plain=16 decodeMs="))
		assertTrue(decode, Regex("""decodeMs=\d+\.\d{3} cachePlain=16$""").containsMatchIn(decode))
	}

	private class Item(
		val path: String,
		val text: String,
		val templateId: Int = 0,
		// Override the item's stored offset or length, for a row that points outside its block.
		val offset: Long? = null,
		val length: Long? = null,
		// A NULL length, which the schema rules out and a debug database could still hold.
		val nullLength: Boolean = false,
		// The item's block id (4), offset (5) or length (6) stored as a REAL, which an INTEGER column
		// keeps when the value is not whole. getLong truncates it, here to one more than the value
		// the writer meant: the next block, a slice one byte on, or one byte too long.
		val realColumn: Int? = null,
		// The row's own content, Brotli-compressed; by default empty, as a blocked row's is.
		val rowText: String? = null,
		// The row's own content as NULL, which the schema rules out and a debug database could hold.
		val nullRow: Boolean = false,
		// The row's compression, by its content type. Every blocked row is Brotli.
		val compression: String = "brotli",
	)

	private fun page(
		path: String,
		title: String,
	) = Item(path, """{"title": "$title"}""", templateId = PAGE_ID)

	/** A Help+Manual topic page, rendered through [HM_TOPIC_ID]. */
	private fun topic(
		path: String,
		title: String,
	) = Item(path, """{"hmTitle": "$title"}""", templateId = HM_TOPIC_ID)

	/** A database below version 4, with no block tables, whose one row is [item] holding its own content. */
	private fun ownRowDatabase(
		item: Item,
		declaredMajorVersion: Int,
	) = database(
		blocks = mapOf(1L to listOf(Item(item.path, item.text, item.templateId, rowText = item.text))),
		declaredMajorVersion = declaredMajorVersion,
		hasBlockTables = false,
	)

	private fun source() = DocumentationContentSource(installedFile, debugFile, 0)

	private fun text(content: DocumentationContent) = content.bytes.toString(Charsets.UTF_8)

	private fun found(
		path: String,
		source: DocumentationContentSource = source(),
	): DocumentationContent {
		val lookup = source.lookupRequestPath(path).lookup
		return (lookup as? DocumentationLookup.Found)?.content ?: throw AssertionError("expected Found, got $lookup")
	}

	/**
	 * Why [path] failed. Never a [TemplateRenderException], the one failure whose message the
	 * transports send: the others can carry SQL text or a file path, and are answered without it.
	 */
	private fun failure(
		path: String,
		source: DocumentationContentSource = source(),
	): Exception {
		val lookup = source.lookupRequestPath(path).lookup
		val cause = (lookup as? DocumentationLookup.Failed)?.cause ?: throw AssertionError("expected Failed, got $lookup")
		assertFalse(cause.toString(), cause is TemplateRenderException)
		return cause
	}

	private fun opens(
		database: SQLiteDatabase,
		file: File? = null,
	) {
		if (file == null) {
			every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns database
		} else {
			every { SQLiteDatabase.openDatabase(file.absolutePath, isNull(), any()) } returns database
		}
	}

	private fun swapToDebugDatabase() {
		debugFile.writeText("newer")
		debugFile.setLastModified(installedFile.lastModified() + 60_000)
	}

	/**
	 * The installed file's one handle, reading [before] until [rewrite] and [after] from then on, as
	 * SQLite's handle does when an installer truncates and rewrites the file under it. With
	 * [rewriteOnBlockRead], the first block read rewrites the file just before it is answered. With
	 * [reopenFails], every open after the first throws, as one mid-copy can.
	 */
	private inner class RewrittenInPlace(
		before: SQLiteDatabase,
		private val after: SQLiteDatabase,
		rewriteOnBlockRead: Boolean = false,
		reopenFails: Boolean = false,
	) {
		private var current = before

		init {
			val handle =
				mockk<SQLiteDatabase>(relaxed = true) {
					every { rawQuery(any(), any()) } answers {
						val sql = firstArg<String>()
						if (rewriteOnBlockRead && current !== after && sql.contains("FROM ContentBlocks")) rewrite()
						current.rawQuery(sql, secondArg<Array<String>?>())
					}
				}
			if (reopenFails) {
				every { SQLiteDatabase.openDatabase(any(), isNull(), any()) } returns handle andThenThrows
					IllegalStateException("mid-copy")
			} else {
				opens(handle)
			}
		}

		fun rewrite() {
			installedFile.writeText("rewritten in place")
			installedFile.setLastModified(installedFile.lastModified() + 60_000)
			current = after
		}
	}

	private fun codec(dictionary: String?) = BrotliDictionaryCodec(dictionary?.let { toDirectByteBuffer(it.toByteArray()) })

	// Quality 1, for a block too big to compress at the pipeline's 11 in reasonable time.
	private fun fastBrotli(text: String): ByteArray {
		Brotli4jLoader.ensureAvailability()
		return Encoder.compress(text.toByteArray(), Encoder.Parameters().setQuality(1))
	}

	/**
	 * A database declaring [declaredMajorVersion]. [blocks]' items are rows with empty content (or
	 * their [Item.rowText]) and an item in their block; [unblocked]'s pages are rows holding their own
	 * Brotli content, empty for [emptyRows]. Each block is stored as one Brotli row, against
	 * [dictionary] when given, unless [blockData] gives its bytes; a block in [missingBlocks] has no
	 * row, and [onBlockRead] runs as a block is read. From version 3 the templates are compressed
	 * too. Template [PAGE_ID] renders a page's title; [HM_TOPIC_ID] is Help+Manual's topic template.
	 *
	 * The query joining ContentBlockItems throws SQLite's error without [hasBlockTables], as it would
	 * on a file without the tables. The original query reads a blocked row's own content, which is
	 * empty unless its item says otherwise, and has four columns: reading a fifth throws, as a real
	 * cursor's does.
	 */
	private fun database(
		blocks: Map<Long, List<Item>> = emptyMap(),
		unblocked: Map<String, String> = emptyMap(),
		emptyRows: Set<String> = emptySet(),
		dictionary: String? = null,
		declaredMajorVersion: Int? = 4,
		hasBlockTables: Boolean = true,
		blockData: Map<Long, ByteArray> = emptyMap(),
		missingBlocks: Set<Long> = emptySet(),
		onBlockRead: () -> Unit = {},
	): SQLiteDatabase {
		val codec = codec(dictionary)
		val blockedQuery: (String) -> Boolean = { it.contains("LEFT JOIN ContentBlockItems") }
		val plainQuery: (String) -> Boolean = { it.contains("FROM   Content") && !it.contains("ContentBlockItems") }
		val stored = mutableMapOf<Long, ByteArray>()
		return mockk(relaxed = true) {
			every { rawQuery(match { it.contains("FROM   Content") }, any()) } answers { cursor(count = 0) }
			if (!hasBlockTables) {
				every { rawQuery(match(blockedQuery), any()) } throws
					SQLiteException("no such table: ContentBlockItems (code 1 SQLITE_ERROR)")
			}

			for ((blockId, items) in blocks) {
				var offset = 0L
				for (item in items) {
					val itemOffset = item.offset ?: offset
					val size =
						item.text
							.toByteArray()
							.size
							.toLong()
					val itemLength = item.length ?: size
					val rowContent = item.rowText?.let { codec.compress(it.toByteArray()) } ?: ByteArray(0)
					if (hasBlockTables) {
						every { rawQuery(match(blockedQuery), arrayOf(item.path)) } answers {
							contentCursor(if (item.nullRow) null else rowContent, item.templateId, item.compression) {
								every { isNull(4) } returns false

								fun real(column: Int) = if (item.realColumn == column) 1 else 0

								fun type(column: Int) = if (real(column) == 1) Cursor.FIELD_TYPE_FLOAT else Cursor.FIELD_TYPE_INTEGER
								every { getLong(4) } returns blockId + real(4)
								every { getType(4) } returns type(4)
								every { getLong(5) } returns itemOffset + real(5)
								every { getType(5) } returns type(5)
								every { isNull(6) } returns item.nullLength
								every { getLong(6) } returns if (item.nullLength) 0 else itemLength + real(6)
								every { getType(6) } returns if (item.nullLength) Cursor.FIELD_TYPE_NULL else type(6)
							}
						}
					}
					every { rawQuery(match(plainQuery), arrayOf(item.path)) } answers {
						contentCursor(rowContent, item.templateId) { fourColumns() }
					}
					offset += size
				}
				val data = blockData[blockId] ?: codec.compress(items.joinToString("") { it.text }.toByteArray())
				if (dictionary != null && blockId !in blockData) {
					// Proof the stream matched into the dictionary: without it, the block cannot decode.
					assertThrows(IOException::class.java) { codec(null).decompress(ByteArrayInputStream(data)) }
				}
				if (blockId !in missingBlocks) stored[blockId] = data
			}
			every { rawQuery(match { it.contains("FROM ContentBlocks") }, any()) } answers {
				onBlockRead()
				val args = secondArg<Array<String>>()
				stored[args.last().toLong()]?.let { blockCursor(firstArg(), args, it) } ?: cursor(count = 0)
			}

			for ((path, text) in unblocked) {
				val data = if (path in emptyRows) ByteArray(0) else codec.compress(text.toByteArray())
				if (hasBlockTables) {
					every { rawQuery(match(blockedQuery), arrayOf(path)) } answers {
						contentCursor(data, templateId = 0) { every { isNull(4) } returns true }
					}
				}
				every { rawQuery(match(plainQuery), arrayOf(path)) } answers {
					contentCursor(data, templateId = 0) { fourColumns() }
				}
			}

			val compressTemplates = declaredMajorVersion != null && declaredMajorVersion >= 3

			fun template(body: String) = if (compressTemplates) codec.compress(body.toByteArray()) else body.toByteArray()
			every { rawQuery(match { it.contains("FROM Templates WHERE id = ?") }, arrayOf("$PAGE_ID")) } answers {
				cursor { every { getString(0) } returns "page.peb" }
			}
			every { rawQuery(match { it.contains("FROM Templates WHERE id = ?") }, arrayOf("$HM_TOPIC_ID")) } answers {
				cursor { every { getString(0) } returns "helpmanual-topic.peb" }
			}
			every { rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("page.peb")) } answers {
				cursor { every { getBlob(0) } returns template("<h1>{{ title }}</h1>") }
			}
			every { rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("helpmanual-topic.peb")) } answers {
				cursor { every { getBlob(0) } returns template("<h1>{{ hmTitle }}</h1>") }
			}
			every { rawQuery(match { it.contains("WHERE name = ?") }, arrayOf("helpmanual-jstopic.peb")) } answers {
				// getInt answers the loader's COUNT(*) existence check, getBlob its read.
				cursor {
					every { getInt(0) } returns 1
					every { getBlob(0) } returns template("""hmLoadTopic({hmTitle:"{{ hmTitle }}"});""")
				}
			}

			every {
				rawQuery(match { it.contains("FROM   sqlite_master") && it.contains("DocumentationDatabaseVersion") }, any())
			} answers { cursor(count = if (declaredMajorVersion == null) 0 else 1) }
			if (declaredMajorVersion != null) {
				every { rawQuery(match { it.contains("FROM   DocumentationDatabaseVersion") }, any()) } answers {
					cursor {
						every { isNull(0) } returns false
						every { getInt(0) } returns declaredMajorVersion
						every { getInt(1) } returns 1
					}
				}
			}
			if (dictionary != null) {
				every {
					rawQuery(match { it.contains("FROM sqlite_master") && it.contains("CompressionDictionary") }, null)
				} answers { cursor() }
				every { rawQuery(match { it.contains("SELECT data FROM CompressionDictionary") }, null) } answers {
					cursor { every { getBlob(0) } returns dictionary.toByteArray() }
				}
			}
		}
	}

	private fun Cursor.fourColumns() {
		// The receiver is explicit because MockK's matcher scope has an isNull() of its own.
		every { this@fourColumns.isNull(any()) } throws IllegalStateException("Couldn't read row 0, col 4 from CursorWindow")
		every { getLong(any()) } throws IllegalStateException("Couldn't read row 0, col 4 from CursorWindow")
	}

	private fun contentCursor(
		bytes: ByteArray?,
		templateId: Int,
		compression: String = "brotli",
		columns: Cursor.() -> Unit,
	) = cursor {
		every { getBlob(0) } returns bytes
		every { getString(1) } returns "text/html"
		every { getString(2) } returns compression
		every { getInt(3) } returns templateId
		columns()
	}

	/**
	 * What SQLite answers [sql], one of the reader's two block queries, for a block of [data]: its
	 * length and first piece, or the piece at [args]' start, which counts from 1 as substr() does.
	 * The piece size is the next to last argument of either.
	 */
	private fun blockCursor(
		sql: String,
		args: Array<String>,
		data: ByteArray,
	): Cursor {
		val first = sql.contains("length(data)")
		val start = if (first) 0 else args[0].toInt() - 1
		val piece = data.copyOfRange(start, minOf(start + args[args.size - 2].toInt(), data.size))
		return if (first) {
			cursor {
				every { getLong(0) } returns data.size.toLong()
				every { getBlob(1) } returns piece
			}
		} else {
			cursor { every { getBlob(0) } returns piece }
		}
	}

	private fun cursor(
		count: Int = 1,
		columns: Cursor.() -> Unit = {},
	) = mockk<Cursor>(relaxed = true) {
		every { this@mockk.count } returns count
		every { moveToFirst() } returns (count > 0)
		columns()
	}

	private companion object {
		const val PAGE_ID = 7
		const val HM_TOPIC_ID = 5

		// Text the dictionary and the page share, so the page's block matches into the dictionary.
		const val SHARED = """<div class="api-item"><h3 class="api-name">docs-sidebar toc-element"""

		// A Y with diaeresis (2 bytes in UTF-8) and an ellipsis (3 bytes).
		const val NON_ASCII = "<p>Ÿ…</p>"
	}
}
