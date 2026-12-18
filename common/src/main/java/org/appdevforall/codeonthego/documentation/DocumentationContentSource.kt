/*
 *  This file is part of Code on the Go.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.documentation

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.annotation.VisibleForTesting
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.ToNumberPolicy
import com.google.gson.reflect.TypeToken
import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.error.PebbleException
import org.appdevforall.codeonthego.utils.BrotliDictionaryCodec
import org.appdevforall.codeonthego.utils.expectsCompressedTemplates
import org.appdevforall.codeonthego.utils.expectsContentBlocks
import org.appdevforall.codeonthego.utils.loadCompressionDictionary
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.io.StringWriter
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Reads [chunks] back to back as one stream, without concatenating them into a new array.
 */
fun chunksAsStream(chunks: List<ByteArray>): InputStream =
	SequenceInputStream(Collections.enumeration(chunks.map { ByteArrayInputStream(it) }))

/**
 * Concatenates byte-array chunks into a single array.
 *
 * @param chunks The byte-array chunks to concatenate.
 * @return The concatenated bytes, or the sole chunk unchanged when only one chunk is provided.
 */
fun joinChunks(chunks: List<ByteArray>): ByteArray {
	if (chunks.size == 1) {
		return chunks[0]
	}
	val joined = ByteArray(chunks.sumOf { it.size })
	var offset = 0
	for (chunk in chunks) {
		chunk.copyInto(joined, offset)
		offset += chunk.size
	}
	return joined
}

/** A `Templates` row's text, Brotli-decoded with [codec], the active database's. */
private fun decompressTemplate(
	codec: BrotliDictionaryCodec,
	body: ByteArray,
): ByteArray = codec.decompress(ByteArrayInputStream(body))

/**
 * One row of documentation content, decoded and rendered, ready to send.
 *
 * Deliberately not a `data class`. Generated equality over a [ByteArray] compares identity, which is
 * never what a caller means, and comparing multi-megabyte content is not what it wants either -- so
 * this used to be a data class with `equals`/`hashCode` overridden back to identity. That left
 * `copy()` behind, returning an object unequal to the one it was copied from. Nothing needs
 * value semantics here, so the class simply does not offer them.
 */
class DocumentationContent(
	val bytes: ByteArray,
	val mimeType: String,
)

/** What a [DocumentationContentSource.lookup] found for a path. */
sealed interface DocumentationLookup {
	data class Found(
		val content: DocumentationContent,
	) : DocumentationLookup

	object NotFound : DocumentationLookup

	/** The path matched more than one row, which means the database is corrupt. */
	data class Ambiguous(
		val rowCount: Int,
	) : DocumentationLookup

	/** The read itself failed. */
	data class Failed(
		val cause: Exception,
	) : DocumentationLookup
}

/**
 * A template could not be loaded, parsed or rendered.
 *
 * Exists so a caller can tell a template diagnostic apart from every other failure on the serving
 * path. That matters because one caller puts the message in an HTTP response body: a template
 * failure names a template, which is the whole point of the ADFA-5405 diagnostic and safe to send,
 * while the [IllegalStateException] a closed or unopenable database raises carries the database's
 * filesystem path, and a `SQLiteException` carries SQL text. Both of those were reaching the
 * response because they share [IllegalStateException] with the diagnostics.
 *
 * Extends [IllegalStateException] rather than replacing it, so callers that only care that the
 * render failed are unaffected.
 */
class TemplateRenderException(
	message: String?,
	cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The documentation database's file changed while a page or a template was read from it, so what
 * was read may come from two files. [DocumentationContentSource] reads the page again; this reaches
 * a caller only when the file changed during the last attempt as well as the first, or the wait
 * before an attempt was interrupted. Its cause, when it has one, is the failure the read ended in,
 * which the change may explain.
 */
internal class DocumentationDatabaseChangedException(
	message: String,
	cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * What [DocumentationContentSource.lookupRequestPath] found, plus the path form that produced it --
 * so a transport reporting a miss or a corrupt row can quote the string that was actually queried.
 */
data class RequestLookup(
	val queriedPath: String,
	val lookup: DocumentationLookup,
)

/**
 * Reads documentation content out of `documentation.db`: the row lookup, reassembly of chunked
 * rows, the shared-dictionary Brotli decode (ADFA-5153) -- one pass through
 * [BrotliDictionaryCodec], with no plain-decode retry, since every brotli row in a
 * dictionary-declaring database is compressed against that dictionary, plugin-contributed rows
 * included (ADFA-5240) -- and the swap to a newer database dropped on the sdcard.
 *
 * One pipeline with two callers (ADFA-5176): `WebServer`, which wraps it in HTTP, and
 * [DocumentationRequestInterceptor], which answers a WebView in-process with no socket at all. A row
 * that is a Pebble template context is rendered here too, so both transports serve a finished page
 * and neither needs the template engine itself. From documentation version 3 (ADFA-3305) templates
 * are Brotli-compressed against the same dictionary as the rows; an earlier database's are plain
 * UTF-8 and are read as they are, since an app update never replaces the installed database.
 *
 * From documentation version 4 (ADFA-6683) some pages are stored up to 64 to a Brotli block: such a
 * row's own content is empty, and its bytes are a slice of the decoded block, which is then served
 * exactly as a decoded row would be. A block that is missing or does not decode, an item outside
 * its block or of zero length or not stored as integers, or a row with an item whose own content is
 * not empty or that is not Brotli, fails the page. Below 4 every row holds its own content, whatever
 * tables the file has.
 *
 * Thread-safe: [lookup] holds a read lock for each attempt at a read, and [withDatabase] for its
 * block, and the swap takes the write lock, since swapping closes the handle a reader could be
 * using. Readers share the read lock. The write lock is taken by an open while no handle is open, a
 * swap or reopen, [close], and [clearTemplateCache], which a page read again calls. A block is
 * decoded and cached under the read lock, and a swap clears the cache under the write lock, so a
 * block decoded from one database is never served from another. A file rewritten in place before
 * the swap check notices is caught by keying on the file's state: each cached block (see
 * [decodedBlock]), and what the file's version and dictionary said (see [FileBound]). Nothing
 * decoded from a row, a block or a template whose read spans a rewrite is served or cached, and a
 * page whose render spans one is never served. Such a page is read again from the start, after the
 * swap check, up to [READ_ATTEMPTS] times in all; so is a page whose read failed, or found no row
 * or more than one, while the file changed, since the change may be why. Once the file has changed
 * during a read, a later attempt that fails or finds no single row is read again too, even if the
 * file holds still meanwhile, since an installer's copy may have paused partway; the last attempt's
 * answer stands unless the file changed during it as well (see [Attempt.mayBeMidCopy]). The check
 * sees the file's length and modification time, so a consistent SQLite write moves them too -- the
 * plugin manager's inserts, say -- and a read spanning one is read again rather than failed. Not in
 * a file in WAL mode, as the plugin manager's read-write open leaves it on Android 9 until
 * ADFA-7399 (a file switched before then can stay so): a commit there may reach only the -wal file.
 * Compiled templates and template names are not keyed so, as that would mean clearing the engine's
 * caches under the read lock or keying them in the loader; they are dropped before a page is read
 * again, and otherwise are the old file's until the swap check reopens the file.
 *
 * @param decodeTemplate Turns a `Templates` row's bytes into the template's text, given the codec
 * for the database it came from. A seam for `:common`'s tests only, which have no brotli4j desktop
 * native (see common/build.gradle.kts); the public constructor always Brotli-decodes.
 */
class DocumentationContentSource internal constructor(
	private val databaseFile: File,
	private val debugDatabaseFile: File,
	debugCheckIntervalMs: Long,
	private val decodeTemplate: (BrotliDictionaryCodec, ByteArray) -> ByteArray,
) : Closeable {
	constructor(
		databaseFile: File,
		debugDatabaseFile: File,
		debugCheckIntervalMs: Long = 1_000,
	) : this(databaseFile, debugDatabaseFile, debugCheckIntervalMs, ::decompressTemplate)

	private val log = LoggerFactory.getLogger(DocumentationContentSource::class.java)

	private val databaseLock = ReentrantReadWriteLock()

	// Read without the lock in the open-on-demand check, hence volatile.
	@Volatile
	private var database: SQLiteDatabase? = null

	// Terminal: openIfNeeded() refuses once this is set, so a straggler call after close() -- a
	// shutdown-time log line, say -- cannot silently reopen a handle nothing will ever close.
	@Volatile
	private var closed = false

	@Volatile
	private var databaseTimestamp: Long = -1

	// Which file the active handle was opened on, so the rewrite check below knows whether the
	// installed file is the one being served.
	@Volatile
	private var activeDatabasePath: String? = null

	/**
	 * Bumped on every swap. A read the file changed during compares it across the reopen before it
	 * is read again, to tell whether the reopen replaced the handle it read (see
	 * [readingAgainIfChanged]). Public for tests only, which assert a swap happened on it.
	 */
	@VisibleForTesting
	@Volatile
	var generation: Long = 0
		private set

	// A debug database whose swap already failed, so a corrupt or unreadable one is not reopened
	// on every check. A newer copy has a different timestamp and is retried, which is the case
	// that matters: replacing the file is exactly how a developer fixes it.
	// Volatile because the check that reads it happens outside the write lock: without it a second
	// thread never sees the first's failure marker and re-attempts openDatabase on the broken file
	// while holding the write lock, serialising every reader behind a failing open -- the exact
	// behaviour this field exists to prevent. A 64-bit read is not atomic on armeabi-v7a either.
	@Volatile
	private var failedDebugSwapTimestamp: Long = -1

	// Same idea for the installed file: a reopen that failed -- typically because an installer is
	// still streaming into it -- is not retried until the file's timestamp moves again.
	@Volatile
	private var failedInstalledSwapTimestamp: Long = -1

	// Decodes Content's brotli rows against the shared dictionary they were compressed with (see
	// ADFA-5153). Built on the first read that needs it after a swap rather than eagerly, then
	// cached for that file. Holds no dictionary -- and so decodes plain brotli -- when the
	// active database declares a version below the dictionary migration. Access only through
	// [codec], which rebuilds it when stale.
	private var codec: FileBound<BrotliDictionaryCodec>? = null

	// Whether the active file's templates are Brotli-compressed (documentation version 3 on), or
	// null until its first render asks. Cleared on every swap: the next database may be either kind.
	@Volatile
	private var templatesCompressed: FileBound<Boolean>? = null

	// Whether the active file stores pages in content blocks (documentation version 4 on), or null
	// until its first read asks. Cleared with the blocks cached from the previous database: a block
	// id names a different block in another database.
	@Volatile
	private var contentBlocks: FileBound<Boolean>? = null

	// Keyed by the file's state as well as the block id: see FileState.
	private val blockCache = ContentBlockCache<BlockKey>(ContentBlockCache.MAX_PLAIN_BYTES)

	// Its own tag, so logcat can be filtered to the block decodes alone. A cache hit is not logged:
	// IdeLogger has debug on in every build, and a hit happens for most requests a page makes.
	private val blockLog = LoggerFactory.getLogger("DocBlocks")

	// The loader reads Templates rows, so a template can reference another one (ADFA-5405). It also
	// makes the engine's own cache the compiled-template cache, keyed by name: a partial pulled in
	// by several pages is compiled once, and dropping a database means invalidating that cache too.
	// A compressed row is decoded with the codec its Content rows use, for the file's state before
	// the row was read; a template whose file changed by the end of its decode fails rather than
	// being compiled and cached from one file's row decoded as another's.
	private val templateLoader =
		DatabaseTemplateLoader({ database }, ::activeFileState) { database, body, file ->
			if (templatesCompressed(database, file)) decodeTemplate(codec(database, file), body) else body
		}

	private val pebbleEngine =
		PebbleEngine
			.Builder()
			.loader(templateLoader)
			.maxRenderedSize(MAX_RENDERED_CHARS)
			.build()

	// Template names by id, for the active database. Content rows reference a template by id; every
	// reference between templates is by name, which is what the loader and the engine cache use.
	private val templateNames = ConcurrentHashMap<Int, String>()

	private val gson: Gson =
		GsonBuilder()
			.setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
			.create()

	private val templateContextType = object : TypeToken<Map<String, Any>>() {}.type

	private val debugCheckIntervalNanos = TimeUnit.MILLISECONDS.toNanos(debugCheckIntervalMs)

	// One interval in the past, so the first lookup still checks for a changed database. The one
	// gate covers both stats: the sdcard debug file and the installed file's rewrite check.
	private val lastSwapCheckNanos = AtomicLong(System.nanoTime() - debugCheckIntervalNanos)

	/**
	 * Opens the installed documentation database if it is not already open.
	 *
	 * @throws IllegalStateException If this source has been closed.
	 */
	fun open() {
		databaseLock.write {
			check(!closed) { "documentation content source for '$databaseFile' is closed" }
			if (database != null) return@write
			switchToDatabase(databaseFile.absolutePath, timestampOf(databaseFile))
		}
	}

	/**
	 * Looks up documentation content by path.
	 *
	 * @param path The documentation path to query.
	 * @return The matching content, or an outcome indicating that no match was found,
	 * an ambiguous match exists, or reading failed.
	 */
	fun lookup(path: String): DocumentationLookup = readLocked(path) { database -> readContent(database, path) }

	/**
	 * A Help+Manual `jstopics` file rendered from its page, or [DocumentationLookup.NotFound]. An
	 * [DocumentationLookup.Ambiguous] result names the page, whose rows are the duplicated ones, so
	 * the path a caller reports is one whose query reproduces them.
	 */
	private fun lookupJsTopic(path: String): RequestLookup {
		val match = JSTOPIC_PATH.matchEntire(path) ?: return RequestLookup(path, DocumentationLookup.NotFound)
		val pagePath = match.groupValues[1] + match.groupValues[2] + ".html"
		val lookup = readLocked(path) { database -> renderJsTopic(database, path, pagePath) ?: DocumentationLookup.NotFound }
		return RequestLookup(if (lookup is DocumentationLookup.Ambiguous) pagePath else path, lookup)
	}

	private fun readLocked(
		path: String,
		block: (SQLiteDatabase) -> DocumentationLookup,
	): DocumentationLookup {
		// The open and the swap check take the write lock when they act, so they run outside the
		// read lock below: a ReentrantReadWriteLock does not upgrade.
		if (!openIfNeeded()) return DocumentationLookup.NotFound

		return try {
			readingAgainIfChanged(path) { attempt ->
				swapDatabaseIfChanged()
				databaseLock.read {
					val database = database ?: return@read DocumentationLookup.NotFound
					attempt.generation = generation
					val before = activeFileState()

					try {
						block(database).also { result ->
							// A miss, or a duplicate, can be the change's doing too: the old file's row
							// not yet in the new one.
							if (result !is DocumentationLookup.Found) {
								checkFileUnchanged(before, path, mayBeMidCopy = attempt.mayBeMidCopy)
							}
						}
					} catch (e: DocumentationDatabaseChangedException) {
						throw e
					} catch (e: Exception) {
						// A read the file changed under can fail for that alone: a row decoded with
						// the other file's dictionary, a block id the new file does not have.
						checkFileUnchanged(before, path, e, attempt.mayBeMidCopy)
						log.error("Cannot read '{}'", path, e)
						DocumentationLookup.Failed(e)
					}
				}
			}
		} catch (e: DocumentationDatabaseChangedException) {
			log.error("Cannot read '{}'", path, e)
			DocumentationLookup.Failed(e)
		}
	}

	/**
	 * [read], run again from the start when the file changed during it, up to [READ_ATTEMPTS] times
	 * in all. Each attempt takes the file's state afresh, so it is decoded by what the file says
	 * then. Before each attempt after the first the swap check runs whatever its interval, so a file
	 * rewritten in place is reopened, and the compiled templates and names read from the old file are
	 * dropped with it rather than rendering the new file's rows. When the handle the attempt read is
	 * not replaced -- the file has not moved since, or the reopen failed -- they are dropped anyway.
	 * In an attempt after the first, a failure or a miss is read again too, except in the last (see
	 * [Attempt.mayBeMidCopy]). Called outside the read lock, which the swap's write lock cannot be
	 * taken under.
	 *
	 * @param read One attempt, which sets [Attempt.generation] under the read lock.
	 * @throws DocumentationDatabaseChangedException When the file changed during the last attempt as
	 * well as the first, or the wait before an attempt was interrupted.
	 */
	private inline fun <T> readingAgainIfChanged(
		path: String,
		read: (Attempt) -> T,
	): T {
		val attempt = Attempt()
		while (true) {
			try {
				return read(attempt)
			} catch (e: DocumentationDatabaseChangedException) {
				if (attempt.number >= READ_ATTEMPTS) throw e
				log.info(
					"Reading '{}' again: the documentation database changed during attempt {} of {}, or before it",
					path,
					attempt.number,
					READ_ATTEMPTS,
				)
				try {
					Thread.sleep(READ_AGAIN_DELAY_MS * attempt.number)
				} catch (interrupted: InterruptedException) {
					Thread.currentThread().interrupt()
					throw e
				}
				if (!closed) {
					swapDatabaseIfChanged(force = true)
					// Compared with the handle the attempt read, not with the generation before this
					// swap: another thread's reopen in between replaced that handle too.
					if (generation == attempt.generation) clearTemplateCache()
				}
				attempt.number++
			}
		}
	}

	/** A read's attempts so far, as [readingAgainIfChanged] runs them. */
	private class Attempt {
		var number = 1

		/** The generation of the handle the current attempt reads: see [DocumentationContentSource.generation]. */
		var generation = NO_GENERATION

		/**
		 * Whether a failure or a miss in this attempt is read again even if the file holds still
		 * during it. The file changed during an earlier attempt, so an installer's copy may have
		 * paused partway, and the handle, reopened on the part-copied file or still the old one if
		 * the reopen failed, reads only part of the new file. The move check cannot tell that pause
		 * from a finished copy. Never the last attempt, whose answer stands: a page that is really
		 * missing is still not found, a moment later.
		 */
		val mayBeMidCopy: Boolean
			get() = number in 2 until READ_ATTEMPTS
	}

	/**
	 * Looks up a request path, retrying with a percent-decoded path when the raw path is not found.
	 * When both stored forms miss, a Help+Manual `jstopics/X.js` is rendered from its page `X.html`,
	 * raw form first (see [lookupJsTopic]); for a duplicated page, the path returned is the page's.
	 *
	 * @param rawPath The request path as received from the client.
	 * @return The path used for the successful lookup and its result.
	 */
	fun lookupRequestPath(rawPath: String): RequestLookup {
		val raw = lookup(rawPath)
		if (raw !is DocumentationLookup.NotFound) return RequestLookup(rawPath, raw)

		val decodedPath = decodeRequestPath(rawPath)
		if (decodedPath != rawPath) {
			val decoded = lookup(decodedPath)
			if (decoded !is DocumentationLookup.NotFound) return RequestLookup(decodedPath, decoded)
		}

		// Only once both stored forms miss, so a stored jstopics row wins under either (ADFA-6618).
		val rendered = lookupJsTopic(rawPath)
		if (rendered.lookup !is DocumentationLookup.NotFound || decodedPath == rawPath) return rendered
		return lookupJsTopic(decodedPath)
	}

	/**
	 * Decodes a request path while preserving literal plus signs.
	 *
	 * @param path The request path to decode.
	 * @return The decoded path, or the original path when decoding fails.
	 */
	private fun decodeRequestPath(path: String): String =
		try {
			URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
		} catch (e: IllegalArgumentException) {
			// A malformed escape ("%zz") is not a reason to fail the request: the caller has already
			// looked the path up verbatim, so there is simply no fallback form left to try.
			log.warn("Cannot decode request path '{}'; using it as-is.", path, e)
			path
		}

	/**
	 * Ensures the documentation database is open and applies any pending database changes.
	 *
	 * Does nothing when the source is closed or the database cannot be opened. No production caller:
	 * [lookup] and [withDatabase] apply a pending swap themselves, so this is the seam a test uses to
	 * drive one directly.
	 */
	@VisibleForTesting
	fun refreshDatabase() {
		if (!openIfNeeded()) return
		swapDatabaseIfChanged()
	}

	/**
	 * Executes [block] with the active documentation database while holding the read lock.
	 *
	 * @param block The operation to execute against the active database.
	 * @return The value produced by [block].
	 * @throws IllegalStateException If the database cannot be opened or the source is closed.
	 */
	fun <T> withDatabase(block: (SQLiteDatabase) -> T): T {
		// The same verdict lookup() acts on, surfaced as a throw because this returns the block's
		// value: could-not-open (or closed) is terminal here too, not a checkNotNull accident.
		check(openIfNeeded()) { "documentation database '$databaseFile' is not open" }
		swapDatabaseIfChanged()

		return databaseLock.read {
			val database = checkNotNull(database) { "documentation database '$databaseFile' is not open" }
			block(database)
		}
	}

	/**
	 * Renders the named template using the supplied JSON context.
	 *
	 * For a caller that knows a well-known template by name -- the bookshelf, say -- rather than
	 * through a `Content` row's `templateId`.
	 *
	 * [contextJson] may run up to [READ_ATTEMPTS] times: a payload built while the file changed is
	 * built again, with the page.
	 *
	 * [contextJson] builds the payload from the same database the template is then loaded from,
	 * under one acquisition. Building it through a separate [withDatabase] and passing the bytes in
	 * would let a debug-database swap land between the two, rendering the new database's template
	 * against the old one's payload. Nesting is not the alternative: [withDatabase] takes the write
	 * lock to check for a swap before it takes the read lock, so a nested call deadlocks.
	 *
	 * @param name The template's `Templates.name`.
	 * @param path The path associated with the rendering request for diagnostics.
	 * @param contextJson Builds the JSON object used as the template context.
	 * @return The rendered content encoded as UTF-8 bytes.
	 * @throws IllegalStateException When the file changed during the last attempt as well as the
	 * first: see [readingAgainIfChanged].
	 */
	fun renderNamedTemplate(
		name: String,
		path: String,
		contextJson: (SQLiteDatabase) -> ByteArray,
	): ByteArray =
		readingAgainIfChanged(path) { attempt ->
			withDatabase { database ->
				attempt.generation = generation
				val file = activeFileState()
				try {
					renderNamed(database, name, contextJson(database), path, file)
				} catch (e: DocumentationDatabaseChangedException) {
					throw e
				} catch (e: Exception) {
					// As in readLocked: a failure the file changed under is read again.
					checkFileUnchanged(file, path, e, attempt.mayBeMidCopy)
					throw e
				}
			}
		}

	/**
	 * Clears all cached templates, compiled and by name.
	 *
	 * Takes the write lock, which `ReentrantReadWriteLock` will not upgrade to from a read hold, so
	 * `withDatabase { clearTemplateCache() }` deadlocks that thread permanently.
	 */
	fun clearTemplateCache() =
		// All three under one write lock: clearing them piecemeal under a concurrent render can hand
		// it a template from before the clear and a tag cache from after it. The engine's two caches
		// are keyed by name, so a template edited under the same name survives without this.
		databaseLock.write {
			templateNames.clear()
			pebbleEngine.templateCache.invalidateAll()
			pebbleEngine.tagCache.invalidateAll()
		}

	/** The last-modified time of [file], or -1 when it does not exist. */
	private fun timestampOf(
		file: File,
		silent: Boolean = true,
	): Long {
		if (!file.exists()) return -1

		val timestamp = file.lastModified()
		if (!silent) {
			val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
			log.debug("{} was last modified at {}.", file, format.format(Date(timestamp)))
		}

		return timestamp
	}

	/** Closes the handle for good: no later call reopens it (see [openIfNeeded]). */
	override fun close() {
		databaseLock.write {
			closed = true
			try {
				database?.close()
			} catch (e: Exception) {
				log.error("Cannot close the documentation database", e)
			}
			database = null
			forgetDatabaseState()
		}
	}

	/**
	 * Ensures that the documentation database is open when the source is active.
	 *
	 * @return `true` if the source is open and has an active database, `false` otherwise.
	 */
	private fun openIfNeeded(): Boolean {
		if (closed) return false
		if (database != null) return true

		return try {
			open()
			database != null
		} catch (e: Exception) {
			// Closed while this one waited for the lock: not a failed open.
			if (!closed) log.error("Cannot open the documentation database '{}'", databaseFile, e)
			false
		}
	}

	/**
	 * Reads and processes documentation content for a path.
	 *
	 * @param path The documentation path to look up.
	 * @return The matching content, or a not-found or ambiguous lookup result.
	 */
	private fun readContent(
		database: SQLiteDatabase,
		path: String,
	): DocumentationLookup {
		// Primed before the row is read, not inside decompressBrotli, so a database's dictionary is
		// loaded on its first content fetch (ADFA-5153's contract) rather than on the first fetch
		// that happens to be Brotli-compressed. Still at most once per database and file state.
		//
		// Best-effort, unlike the call inside the decode: this is an optimisation, and letting a
		// transient failure here propagate would fail *every* lookup -- including rows with
		// compression = 'none', which need no dictionary at all. Nothing is cached, so the next read
		// retries, and a brotli row that genuinely cannot resolve its dictionary still fails loudly
		// from decompressBrotli.
		//
		// The file's state is taken before any of its reads, so everything this read decides from
		// the file is keyed by a state no later than the one it read (see FileBound).
		val fileBefore = activeFileState()
		try {
			codec(database, fileBefore)
		} catch (e: Exception) {
			log.warn("Could not prime the compression dictionary; will retry on the next read: {}", e.message)
		}

		val blocked = contentBlocks(database, fileBefore)
		queryContent(database, path, blocked).use { cursor ->
			if (cursor.count == 0) return DocumentationLookup.NotFound
			if (cursor.count != 1) return DocumentationLookup.Ambiguous(cursor.count)

			cursor.moveToFirst()
			val mimeType = cursor.getString(1)
			val templateId = cursor.getInt(3)

			val decoded = rowBytes(database, path, cursor, fileBefore, blocked)
			val bytes = if (templateId > 0) render(database, templateId, decoded, path, fileBefore) else decoded

			return DocumentationLookup.Found(DocumentationContent(bytes, mimeType))
		}
	}

	/**
	 * [path]'s Content row: content, MIME type, compression and template id, then -- when [blocked],
	 * the file declaring content blocks -- the row's block id, offset and length, NULL when it has no
	 * block.
	 *
	 * Such a file always gets the blocked query: one missing the block tables fails the read with
	 * SQLite's error rather than serving its blocked rows' empty content.
	 */
	private fun queryContent(
		database: SQLiteDatabase,
		path: String,
		blocked: Boolean,
	): Cursor = database.rawQuery(if (blocked) BLOCKED_CONTENT_QUERY else CONTENT_QUERY, arrayOf(path))

	/**
	 * Whether the active file, in state [file], stores pages in content blocks, from the version it
	 * declares; asked once per file state (see [FileBound]). A read asks once, before its query, and
	 * both picks the query and decodes the row by that one answer. A failure to read the version is
	 * not cached, so it fails this read and the next read asks again.
	 */
	private fun contentBlocks(
		database: SQLiteDatabase,
		file: FileState,
	): Boolean =
		contentBlocks.valueFor(file)
			?: expectsContentBlocks(database).also { contentBlocks = FileBound(file, it) }

	/**
	 * The plain bytes of the row [cursor] is on, a [queryContent] result: the row's slice of its
	 * decoded block when it has one, else its own content decoded (see [decodeRow]).
	 *
	 * @param fileBefore The active file's state, taken before [cursor]'s query ran (see [decodedBlock]).
	 * @param blocked What [contentBlocks] said for [fileBefore], which picked [cursor]'s query.
	 */
	private fun rowBytes(
		database: SQLiteDatabase,
		path: String,
		cursor: Cursor,
		fileBefore: FileState,
		blocked: Boolean,
	): ByteArray {
		if (!blocked || cursor.isNull(BLOCK_ID_COLUMN)) {
			// NOT NULL in the schema, but a debug database can hold one.
			val content = checkNotNull(cursor.getBlob(0)) { "Content row '$path' has NULL content" }
			val compression = cursor.getString(2)
			// A blocked row's own content is empty, and every blocked row is Brotli. Such a row with
			// no item has lost its way to its bytes; an empty Brotli row is never valid anyway, so the
			// read fails here, naming the likely cause. An empty uncompressed row is an empty file.
			check(!(blocked && compression == "brotli" && content.isEmpty())) {
				"Content row '$path' is empty and has no ContentBlockItems row"
			}
			return decodeRow(database, path, content, compression, fileBefore)
		}
		val blockId = cursor.getLong(BLOCK_ID_COLUMN)
		// Version 4 empties a blocked row's content (x''). Bytes there as well, or NULL, mean the
		// file is not what it declares, and nothing says which copy is the page.
		val ownContent =
			checkNotNull(cursor.getBlob(0)) {
				"Content row '$path' has a ContentBlockItems row in block $blockId and NULL content"
			}
		check(ownContent.isEmpty()) {
			"Content row '$path' has a ContentBlockItems row in block $blockId and content of its own"
		}
		// Every blocked row is Brotli. Another with an item is not what the file declares either.
		check(cursor.getString(2) == "brotli") {
			"Content row '$path' has a ContentBlockItems row in block $blockId and is not Brotli"
		}
		// Both NOT NULL in the schema; read as 0 they would slice an empty page out of the block.
		check(!cursor.isNull(BLOCK_ID_COLUMN + 1) && !cursor.isNull(BLOCK_ID_COLUMN + 2)) {
			"ContentBlockItems row for '$path' in block $blockId has no offset or length"
		}
		// SQLite keeps a value an INTEGER column cannot hold exactly, 1.5 say, and getLong truncates
		// it, which would slice the wrong bytes or read the wrong block.
		check((BLOCK_ID_COLUMN..BLOCK_ID_COLUMN + 2).all { cursor.getType(it) == Cursor.FIELD_TYPE_INTEGER }) {
			"ContentBlockItems row for '$path' in block $blockId has a block id, offset or length that is not an integer"
		}
		val offset = cursor.getLong(BLOCK_ID_COLUMN + 1)
		val length = cursor.getLong(BLOCK_ID_COLUMN + 2)
		return sliceBlockItem(decodedBlock(database, blockId, path, fileBefore), blockId, offset, length)
	}

	/**
	 * Block [blockId] decoded, from the cache or else read and Brotli-decoded with the codec the
	 * database's Content rows use, then cached.
	 *
	 * Served only if the active file is still in [fileBefore], the state it was in before the row
	 * naming the block was read, and cached under that state. An installer rewrites the installed
	 * file in place, under the open handle, which then reads the new file's rows until the rewrite
	 * check reopens it, up to a check interval later. A block cached from the old file is under the
	 * old state, so it is never sliced for a row of the new one; and a rewrite that lands between the
	 * row and its block fails the attempt, since the two may come from different files, and the
	 * page is read again (see [readingAgainIfChanged]).
	 *
	 * @param path The page being served, for the failure and the log line.
	 * @throws IllegalStateException When the database has no such block, or it has no data, or the
	 * file changed during the read.
	 * @throws IOException When the block does not decode.
	 */
	private fun decodedBlock(
		database: SQLiteDatabase,
		blockId: Long,
		path: String,
		fileBefore: FileState,
	): ByteArray {
		val key = BlockKey(blockId, fileBefore)
		blockCache.get(key)?.let { block ->
			checkFileUnchanged(fileBefore, path)
			return block
		}

		val compressed = readContentBlock(database, blockId, path)

		val codec = codec(database, fileBefore)
		val started = System.nanoTime()
		val block =
			try {
				codec.decompress(chunksAsStream(compressed))
			} catch (e: Exception) {
				// The new file's block decoded with the old file's dictionary, not a broken block.
				checkFileUnchanged(fileBefore, path, e)
				// Logged with the database, as a template that does not decode is: the message leaves
				// it out, and a debug database on the sdcard is the usual suspect.
				log.error("Content block {} in '{}' does not decode; page '{}' fails", blockId, database.path, path, e)
				throw IOException("Content block $blockId does not decode, for path '$path'", e)
			}
		val decodeNanos = System.nanoTime() - started
		checkFileUnchanged(fileBefore, path)
		val cached = blockCache.put(key, block)

		if (blockLog.isDebugEnabled) {
			blockLog.debug(
				"decode block={} path={} compressed={} plain={} decodeMs={} cachePlain={}",
				blockId,
				path,
				compressed.sumOf { it.size },
				block.size,
				String.format(Locale.ROOT, "%.3f", decodeNanos / 1_000_000.0),
				cached,
			)
		}
		return block
	}

	/** The active file's state now: see [FileState]. Two stat calls, cheap beside the query. */
	private fun activeFileState(): FileState {
		val file = File(checkNotNull(activeDatabasePath) { "no documentation database is active" })
		return FileState(file.length(), file.lastModified())
	}

	/**
	 * Fails the read when the active file is no longer in [before]: see [decodedBlock]. The page is
	 * then read again (see [readingAgainIfChanged]).
	 *
	 * @param cause The failure the read ended in, when it did, which the change may explain.
	 * @param mayBeMidCopy Fail it anyway: the read failed or found no single row after the file
	 * changed during an earlier attempt (see [Attempt.mayBeMidCopy]).
	 */
	private fun checkFileUnchanged(
		before: FileState,
		path: String,
		cause: Throwable? = null,
		mayBeMidCopy: Boolean = false,
	) {
		if (mayBeMidCopy || activeFileState() != before) {
			throw DocumentationDatabaseChangedException("The documentation database changed while '$path' was read", cause)
		}
	}

	/** The decoded bytes the block cache holds now. */
	@VisibleForTesting
	fun cachedBlockBytes(): Long = blockCache.plainBytes()

	/**
	 * A row's content: its chunks joined, and Brotli-decoded when its content type says so, with the
	 * codec for [file], the active file's state before the row was read.
	 *
	 * @throws IllegalStateException When the file changed during the read: see [decodedBlock].
	 */
	private fun decodeRow(
		database: SQLiteDatabase,
		path: String,
		firstChunk: ByteArray,
		compression: String,
		file: FileState,
	): ByteArray {
		val chunks = readChunks(database, path, firstChunk)
		val bytes = if (compression == "brotli") decompressBrotli(database, chunks, file) else joinChunks(chunks)
		// A rewrite since [file] was taken makes the row the new file's, decoded with the old file's
		// codec, which can succeed with wrong bytes; a chunked row can even be part of each.
		checkFileUnchanged(file, path)
		return bytes
	}

	/**
	 * Help+Manual's in-page navigation loads `jstopics/X.js`, a JavaScript copy of topic `X`. The
	 * documentation pipeline stores each topic once, as the JSON its page `X.html` renders from
	 * through [HM_TOPIC_TEMPLATE], and drops the copies (ADFA-6618), so a miss for one is rendered
	 * from that JSON with [JSTOPIC_TEMPLATE].
	 *
	 * @param pagePath The page [path] is the `jstopics` file of.
	 * @return The rendered copy; [DocumentationLookup.Ambiguous] when the page row is duplicated; or
	 * null -- the request stays a plain miss -- when the page has no row or is not a
	 * [HM_TOPIC_TEMPLATE] page, or the database has no [JSTOPIC_TEMPLATE].
	 */
	private fun renderJsTopic(
		database: SQLiteDatabase,
		path: String,
		pagePath: String,
	): DocumentationLookup? {
		val fileBefore = activeFileState()
		val blocked = contentBlocks(database, fileBefore)
		queryContent(database, pagePath, blocked).use { cursor ->
			if (cursor.count > 1) return DocumentationLookup.Ambiguous(cursor.count)
			if (!cursor.moveToFirst()) return null
			val templateId = cursor.getInt(3)
			if (templateId <= 0) return null
			val pageTemplate = templateNames.getOrPut(templateId) { templateName(database, templateId, pagePath) }
			if (pageTemplate != HM_TOPIC_TEMPLATE || !templateLoader.resourceExists(JSTOPIC_TEMPLATE)) return null

			val json = rowBytes(database, pagePath, cursor, fileBefore, blocked)
			val rendered = renderNamed(database, JSTOPIC_TEMPLATE, json, path, fileBefore)
			return DocumentationLookup.Found(DocumentationContent(rendered, JSTOPIC_MIME_TYPE))
		}
	}

	/**
	 * Renders a template using the provided JSON context.
	 *
	 * @param templateId The identifier of the template to render.
	 * @param contextJson The JSON-encoded context supplied to the template.
	 * @param file The active file's state, taken before the row holding [contextJson] was read.
	 * @return The rendered template content encoded as UTF-8 bytes.
	 */
	private fun render(
		database: SQLiteDatabase,
		templateId: Int,
		contextJson: ByteArray,
		path: String,
		file: FileState,
	): ByteArray {
		val name =
			templateNames.getOrPut(templateId) {
				if (log.isDebugEnabled) log.debug("Template name cache miss for id {}, path '{}'.", templateId, path)
				templateName(database, templateId, path)
			}

		return renderNamed(database, name, contextJson, path, file)
	}

	/**
	 * Renders the named template using the provided JSON context.
	 *
	 * Callers hold the read lock, since the loader the engine resolves through reads the active
	 * database -- for this template and for every one it references.
	 *
	 * @param database The active database, which every template is loaded from.
	 * @param name The template's `Templates.name`.
	 * @param contextJson The JSON-encoded context supplied to the template.
	 * @param path The content path associated with the rendering request.
	 * @param file The active file's state, taken before this render's database reads.
	 * @return The rendered template content encoded as UTF-8 bytes.
	 * @throws IllegalStateException When the file is no longer in state [file] once the template has
	 * rendered: see [checkFileUnchanged].
	 */
	private fun renderNamed(
		database: SQLiteDatabase,
		name: String,
		contextJson: ByteArray,
		path: String,
		file: FileState,
	): ByteArray {
		// Resolved here, before the engine runs, so a failure to read the version arrives as itself
		// rather than inside the loader, which would report it as a template that does not decode.
		templatesCompressed(database, file)

		val contextString = contextJson.toString(Charsets.UTF_8)
		if (contextString.isBlank() || contextString.trim() == "null") {
			throw TemplateRenderException("Template '$name' has empty or null JSON context, for path '$path'")
		}
		val context: Map<String, Any> = gson.fromJson(contextString, templateContextType)

		return try {
			val rendered = StringWriter().also { pebbleEngine.getTemplate(name).evaluate(it, context) }.toString().toByteArray()
			// The loader checks only the state it takes itself, so a template it first loads after a
			// rewrite is the new file's, which would render the old file's context without an error.
			checkFileUnchanged(file, path)
			rendered
		} catch (e: PebbleException) {
			// The loader's own change check, passed on as itself so the page is read again.
			generateSequence<Throwable>(e) { it.cause }
				.filterIsInstance<DocumentationDatabaseChangedException>()
				.firstOrNull()
				?.let { throw it }
			// PebbleException formats getMessage() as "<text> (<file>:<line>)". When it carries
			// neither -- the loader's throws, and the rendered-size limit -- that suffix is a bare
			// "(?:?)" in the response body; when it carries both, as a parse error in a template
			// does, it is the diagnostic that says which template and line to go fix.
			val message = if (e.fileName == null && e.lineNumber == null) e.pebbleMessage else e.message
			throw TemplateRenderException(message, e)
		} catch (e: StackOverflowError) {
			// Templates can reference each other now (ADFA-5405), so they can also reference each
			// other in a cycle, which Pebble resolves by recursing until the stack runs out. Raised
			// here as an exception because an Error passes through every catch on this path: the
			// client would get a closed socket with no status line and nothing naming the template.
			throw TemplateRenderException(
				"Rendering template '$name' overflowed the stack; check for a reference cycle between templates",
				e,
			)
		}
	}

	/**
	 * Whether the active file's templates, in state [file], are Brotli-compressed, from the version it
	 * declares; asked once per file state (see [FileBound]). A failure to read the version is not
	 * cached, so the next render asks again.
	 */
	private fun templatesCompressed(
		database: SQLiteDatabase,
		file: FileState,
	): Boolean =
		templatesCompressed.valueFor(file)
			?: expectsCompressedTemplates(database).also { templatesCompressed = FileBound(file, it) }

	/**
	 * Resolves a template id to the name the engine loads it by.
	 *
	 * @param templateId The database identifier of the template.
	 * @param path The content path associated with the template.
	 * @return The template's name.
	 * @throws TemplateRenderException If the template is missing, has multiple database rows, or
	 * cannot be read.
	 */
	private fun templateName(
		database: SQLiteDatabase,
		templateId: Int,
		path: String,
	): String =
		try {
			database.rawQuery("SELECT name FROM Templates WHERE id = ?", arrayOf(templateId.toString())).use { cursor ->
				when {
					cursor.count > 1 -> {
						throw TemplateRenderException("Template ID $templateId is shared by more than one template")
					}

					!cursor.moveToFirst() -> {
						throw TemplateRenderException("Template ID $templateId not found in the database, for path '$path'")
					}

					// The same guard the loader applies to getBlob. getString returns a platform
					// type, so a NULL name column yields null and the implicit null check throws a
					// bare NPE -- rewrapped below as the generic message, losing both the column
					// and, unlike the loader's path, the template's identity.
					else -> {
						cursor.getString(0)
							?: throw TemplateRenderException("Template ID $templateId has no name, for path '$path'")
					}
				}
			}
		} catch (e: TemplateRenderException) {
			throw e
		} catch (e: RuntimeException) {
			// Not the raw exception: a SQLiteException's message carries SQL text and one caller
			// puts a TemplateRenderException's message in an HTTP response body.
			throw TemplateRenderException("Cannot read the template for ID $templateId", e)
		}

	/**
	 * Content over [CONTENT_CHUNK_SIZE] is split across rows named `path-1`, `path-2`, ... The
	 * chunks stay a list rather than being concatenated: accumulating into a
	 * ByteArrayOutputStream held its doubling buffer *and* the copy from toByteArray() live
	 * alongside the decompressed output, roughly 35 MB transient for the largest bundled PDF.
	 */
	private fun readChunks(
		database: SQLiteDatabase,
		path: String,
		firstChunk: ByteArray,
	): List<ByteArray> {
		val chunks = mutableListOf(firstChunk)
		if (firstChunk.size != CONTENT_CHUNK_SIZE) return chunks

		var chunkNumber = 1
		var chunk = firstChunk
		while (chunk.size == CONTENT_CHUNK_SIZE) {
			database.rawQuery(CHUNK_QUERY, arrayOf("$path-$chunkNumber")).use { cursor ->
				if (!cursor.moveToFirst()) return chunks
				chunk = cursor.getBlob(0)
				chunks.add(chunk)
				chunkNumber++
			}
		}

		return chunks
	}

	/**
	 * Decompresses one Brotli-compressed Content row, attaching the shared dictionary when the
	 * active database declares one. Every brotli row in such a database is compressed against it,
	 * whether built offline or contributed by a plugin (ADFA-5240), so a single decode is enough
	 * and a failure is a real failure -- not, as it once was, a row that might simply have been
	 * written the other way.
	 *
	 * @param database The database used to obtain the Brotli dictionary.
	 * @param chunks The compressed content chunks.
	 * @param file The active file's state, taken before the row was read.
	 * @return The decompressed content.
	 */
	private fun decompressBrotli(
		database: SQLiteDatabase,
		chunks: List<ByteArray>,
		file: FileState,
	): ByteArray = codec(database, file).decompress(chunksAsStream(chunks))

	/**
	 * The codec for the active file in state [file], (re)built on the first use after a swap or a
	 * change of state (see [FileBound]): a file rewritten in place may carry another dictionary.
	 *
	 * Only cached on a clean build -- a definitive dictionary or a definitive absence, per
	 * [loadCompressionDictionary]'s contract -- so an unexpected exception caches nothing and the
	 * next read retries, rather than caching a transient failure as "no dictionary" for the rest of
	 * this file's lifetime.
	 *
	 * @param database The active documentation database.
	 * @return The codec holding that file's dictionary, dictionary-free when it declares none.
	 */
	private fun codec(
		database: SQLiteDatabase,
		file: FileState,
	): BrotliDictionaryCodec =
		synchronized(this) {
			codec.valueFor(file)
				?: BrotliDictionaryCodec(loadCompressionDictionary(database)).also { codec = FileBound(file, it) }
		}

	/**
	 * Applies a pending database replacement when the active database file is stale.
	 *
	 * Checks for a newer debug database before checking whether the installed database was rewritten.
	 * Change detection is rate-limited unless [force]d, and this method must not be called while
	 * holding the read lock.
	 *
	 * @param force Check now: a read has just seen the file change (see [readingAgainIfChanged]).
	 */
	private fun swapDatabaseIfChanged(force: Boolean = false) {
		if (!force && !swapCheckDue()) return
		if (swapDebugDatabaseIfNewer()) return
		reopenInstalledDatabaseIfRewritten()
	}

	/**
	 * Determines whether a database change check is due and claims the check interval when permitted.
	 *
	 * @return `true` if this call may perform the check, `false` if the interval has not elapsed or another thread claimed it.
	 */
	private fun swapCheckDue(): Boolean {
		val now = System.nanoTime()
		val last = lastSwapCheckNanos.get()
		if (now - last < debugCheckIntervalNanos) return false
		return lastSwapCheckNanos.compareAndSet(last, now)
	}

	/**
	 * Checks for a newer debug database and switches to it when available.
	 *
	 * @return `true` if a newer debug database was found and processed, `false` otherwise.
	 */
	private fun swapDebugDatabaseIfNewer(): Boolean {
		val debugTimestamp = timestampOf(debugDatabaseFile)
		if (debugTimestamp <= databaseTimestamp || debugTimestamp == failedDebugSwapTimestamp) return false

		databaseLock.write {
			// Closed, or another thread swapped, while this one waited for the lock.
			if (closed) return@write
			if (debugTimestamp <= databaseTimestamp || debugTimestamp == failedDebugSwapTimestamp) return@write

			try {
				switchToDatabase(debugDatabaseFile.absolutePath, debugTimestamp)
				failedDebugSwapTimestamp = -1
				log.info("Swapped to the debug database '{}'.", debugDatabaseFile)
			} catch (e: Exception) {
				failedDebugSwapTimestamp = debugTimestamp
				log.error(
					"Cannot swap to debug database '{}'; ignoring it until it changes.",
					debugDatabaseFile,
					e,
				)
			}
		}
		return true
	}

	/**
	 * Reopens the installed database when its file has been rewritten.
	 */
	private fun reopenInstalledDatabaseIfRewritten() {
		if (activeDatabasePath != databaseFile.absolutePath) return

		val installedTimestamp = timestampOf(databaseFile)
		if (installedTimestamp == databaseTimestamp || installedTimestamp == failedInstalledSwapTimestamp) return

		databaseLock.write {
			// Closed while this one waited for the lock: not a failed reopen.
			if (closed) return@write
			if (installedTimestamp == databaseTimestamp || installedTimestamp == failedInstalledSwapTimestamp) return@write

			try {
				switchToDatabase(databaseFile.absolutePath, installedTimestamp)
				failedInstalledSwapTimestamp = -1
				log.info("Installed database '{}' was rewritten in place; reopened it.", databaseFile)
			} catch (e: Exception) {
				// Typically an installer still streaming into the file. The timestamp moves again
				// when it finishes, which is what retries this.
				failedInstalledSwapTimestamp = installedTimestamp
				log.error(
					"Cannot reopen the rewritten installed database '{}'; ignoring it until it changes.",
					databaseFile,
					e,
				)
			}
		}
	}

	/**
	 * Opens [path] as the active database and refreshes state associated with the active file.
	 *
	 * The replacement database is opened before the previous database is closed, so a failed open
	 * preserves the existing active database.
	 *
	 * @param path The path of the replacement database.
	 * @param timestamp The replacement database's recorded timestamp.
	 */
	private fun switchToDatabase(
		path: String,
		timestamp: Long,
	) {
		// Belt and braces for close()'s terminality: every caller holds the write lock, as does
		// close(), so this check cannot race the close it guards against -- a swap that was already
		// past its own closed check when close() took the lock still cannot reopen a handle.
		check(!closed) { "documentation content source for '$databaseFile' is closed" }

		val opened = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
		val previous = database

		database = opened
		activeDatabasePath = path
		databaseTimestamp = timestamp
		forgetDatabaseState()
		generation++

		try {
			previous?.close()
		} catch (e: Exception) {
			log.error("Cannot close previous database", e)
		}
	}

	/**
	 * Drops everything read from the active database, on every swap -- to the debug database, or a
	 * reopen of the rewritten installed file -- and on [close]. Callers hold the write lock.
	 */
	private fun forgetDatabaseState() {
		// A different database can carry a different dictionary (or none), and decoding its rows
		// against the previous one can succeed with wrong bytes rather than fail (see
		// BrotliDictionaryCodec). A null codec can only be rebuilt, never reused.
		codec = null
		// The new database may store its templates the other way, and against its own dictionary:
		// the compiled templates go with the cache clear below.
		templatesCompressed = null
		clearTemplateCache()
		// It may store its pages the other way too, and its block ids name different blocks.
		contentBlocks = null
		blockCache.clear()
	}

	/**
	 * The active file's length and modification time, as the file system reports them: what an
	 * installer's rewrite in place changes. The rewrite check relies on the modification time moving
	 * too; neither installer sets it.
	 */
	private data class FileState(
		val length: Long,
		val lastModified: Long,
	)

	/**
	 * [value], read from the active file while it was in state [file]. An installer rewrites the
	 * installed file in place, under the open handle, which reads the new file at once; the swap
	 * check reopens it, dropping everything read from the old one, up to a check interval later. In
	 * between, a value read from the old file -- its version, its dictionary -- is not the new one's,
	 * and acting on it fails the new file's pages or decodes them wrong. Kept with the state it was
	 * read in, it is read again when the state moves.
	 */
	private class FileBound<T : Any>(
		val file: FileState,
		val value: T,
	)

	/** This value, if it was read while the active file was in state [file]: see [FileBound]. */
	private fun <T : Any> FileBound<T>?.valueFor(file: FileState): T? = this?.takeIf { it.file == file }?.value

	private data class BlockKey(
		val blockId: Long,
		val file: FileState,
	)

	companion object {
		const val CONTENT_CHUNK_SIZE = 1024 * 1024

		// Bounds a render whose output grows without end -- a runaway {% for %}, say -- which would
		// otherwise raise OutOfMemoryError, an Error every catch on this path misses. Pebble's own
		// default is unbounded, so this is a cap where there was none: it has to be high enough
		// that no real page reaches it and low enough that it fires before the heap does.
		//
		// Pebble counts characters, so 4 Mi chars is an 8 MB char[], and the doubling step that
		// reaches it holds the old 8 MB and the new 16 MB at once, then toString() copies another
		// 8 MB -- ~32 MB transient against a 192-256 MB heap. 16 MiB failed that test, which is
		// why it never fired. The largest rendered page is not measurable from this repo, so the
		// margin above it is deliberately wide rather than tight: the only thing this has to
		// catch is unbounded growth, and unbounded growth passes any finite number.
		//
		// Untemplated content is irrelevant to it. render() runs only for templateId > 0, so the
		// multi-megabyte rows readChunks exists for -- the bundled PDFs -- never reach the writer.
		private const val MAX_RENDERED_CHARS = 4 * 1024 * 1024

		// A read the file changed during is read again, up to this many times in all, 50 then 100 ms
		// apart so a write still in progress can finish. An installer rewriting the file in place
		// moves it with every write until the copy ends, and an attempt after the copy reads the new
		// file whole. In attempt 2 a miss or a failure is read again even if the copy has paused (see
		// [Attempt.mayBeMidCopy]); the last attempt's answer stands. Each of the plugin manager's
		// documentation calls writes in one transaction: up to two for a plugin's install or removal,
		// tooltips then Tier 3, and one per plugin whose documentation the startup check finds
		// missing. A read spanning one is read again, and fails only if another lands in its last
		// attempt. Not in a file in WAL mode, as the plugin manager's read-write open leaves it on
		// Android 9 until ADFA-7399 (a file switched before then can stay so): a commit there may
		// reach only the -wal file, leaving the length and modification time as they were. Until
		// ADFA-7399, that open can also write android_metadata, in transactions of its own.
		private const val READ_ATTEMPTS = 3
		private const val READ_AGAIN_DELAY_MS = 50L

		// No handle: generation counts from 0, and the first open makes it 1.
		private const val NO_GENERATION = -1L

		private const val CONTENT_QUERY = """
			SELECT C.content, CT.value, CT.compression, C.templateId
			FROM   Content C, ContentTypes CT
			WHERE  C.contentTypeID = CT.id
			AND    C.path = ?
		"""

		// CONTENT_QUERY's four columns, then the row's item; a row with no item joins to NULLs. The
		// item's key is ContentBlockItems' primary key, so the join cannot duplicate a row. "offset"
		// is quoted because OFFSET is an SQL keyword.
		private const val BLOCKED_CONTENT_QUERY = """
			SELECT C.content, CT.value, CT.compression, C.templateId, CBI.blockId, CBI."offset", CBI.length
			FROM   Content C
			JOIN   ContentTypes CT ON C.contentTypeID = CT.id
			LEFT JOIN ContentBlockItems CBI ON CBI.contentId = C.id
			WHERE  C.path = ?
		"""

		private const val BLOCK_ID_COLUMN = 4

		private const val CHUNK_QUERY = "SELECT content FROM Content WHERE path = ? AND languageId = 1"

		// A Help+Manual topic's JavaScript copy, beside its page: i/jstopics/X.js for i/X.html.
		private val JSTOPIC_PATH = Regex("""(.*/)?jstopics/([^/]+)\.js""")
		private const val HM_TOPIC_TEMPLATE = "helpmanual-topic.peb"
		private const val JSTOPIC_TEMPLATE = "helpmanual-jstopic.peb"
		private const val JSTOPIC_MIME_TYPE = "text/javascript"
	}
}
