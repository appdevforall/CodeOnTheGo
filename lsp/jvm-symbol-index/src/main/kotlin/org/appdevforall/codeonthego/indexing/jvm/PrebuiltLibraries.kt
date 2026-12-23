package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.decoder.BrotliInputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * The library rows CoGo ships prebuilt (ADFA-7441), so a library whose content identity is listed is
 * imported instead of scanned. Each library is one file written by
 * [SQLiteIndex.exportSource][org.appdevforall.codeonthego.indexing.SQLiteIndex.exportSource] and
 * Brotli-compressed; the [manifest][MANIFEST] lists each library's identity, file and row count.
 *
 * An import decompresses only its own library, to a temporary file in [tempDir] that it deletes
 * afterwards, and imports run one at a time, so the phone holds at most one library uncompressed.
 *
 * @param bundle Identifies this set of libraries, so the sources it pins can be told from another set's; never 0.
 * @param open Opens a library's file, decompressed, by the name the manifest gives.
 */
class PrebuiltLibraries internal constructor(
	private val libraries: Map<String, Library>,
	val bundle: Int,
	private val tempDir: File,
	private val open: (String) -> InputStream,
) {
	/** One prebuilt library: its content [identity], its [file] and how many [rows] it holds. */
	data class Library(
		val identity: String,
		val file: String,
		val rows: Int,
	)

	/** The prebuilt library with [identity], or null if none is shipped. */
	operator fun get(identity: String): Library? = libraries[identity]

	/** Every prebuilt library. */
	val all: Collection<Library> get() = libraries.values

	/**
	 * Imports the library with [identity] into [index] as that source, recording [identity] as its
	 * fingerprint, and returns its row count. Throws if it isn't shipped or its file can't be read.
	 * [onRows] gets the rows imported so far after each batch; see [SQLiteIndex.importSource].
	 */
	suspend fun importInto(
		index: JvmSymbolIndex,
		identity: String,
		onRows: ((Int) -> Unit)? = null,
	): Int {
		val library = libraries[identity] ?: throw FileNotFoundException("No prebuilt library $identity")
		return importMutex.withLock {
			tempDir.mkdirs()
			val temp = File.createTempFile("prebuilt-", ".db", tempDir)
			try {
				open(library.file).use { input -> temp.outputStream().use { input.copyTo(it) } }
				index.importSource(identity, identity, temp, onRows)
			} finally {
				SQLiteIndex.deleteDatabaseFiles(temp)
			}
		}
	}

	companion object {
		private val log = LoggerFactory.getLogger(PrebuiltLibraries::class.java)

		private var tempSwept = false

		/**
		 * Held for an import's whole temporary file lifetime: each source indexes in its own job, and a
		 * re-created language server may build another instance while the old one still imports.
		 */
		private val importMutex = Mutex()

		/** The asset directory the build writes the manifest and library files into. */
		const val ASSET_DIR = "prebuilt-jvm-symbols"

		/** The manifest's file name. */
		const val MANIFEST = "manifest.txt"

		/** The manifest's first line, which names its layout. */
		const val MANIFEST_HEADER = "jvm-symbol-prebuilt 1"

		/**
		 * Reads a [manifest]: [MANIFEST_HEADER], then `format <n>`, then one `identity<TAB>file<TAB>rows` line
		 * per library. Returns null, so every library is scanned, for another layout or a format other than
		 * [formatVersion]: a library built at another format would not match the index's columns.
		 */
		fun parse(
			manifest: String,
			formatVersion: Int,
			tempDir: File,
			open: (String) -> InputStream,
		): PrebuiltLibraries? {
			val lines = manifest.lines().filter { it.isNotBlank() }
			if (lines.getOrNull(0) != MANIFEST_HEADER) {
				log.warn("Prebuilt manifest has an unknown header: {}", lines.firstOrNull())
				return null
			}
			if (lines.getOrNull(1) != "format $formatVersion") {
				log.info("Prebuilt libraries are {}, the index is format {}; scanning instead", lines.getOrNull(1), formatVersion)
				return null
			}
			val libraries =
				lines.drop(2).associate { line ->
					val parts = line.split('\t')
					require(parts.size == 3) { "Bad prebuilt manifest line: $line" }
					parts[0] to Library(parts[0], parts[1], parts[2].toInt())
				}
			// 0 means unpinned.
			return PrebuiltLibraries(libraries, (manifest.hashCode() and Int.MAX_VALUE).coerceAtLeast(1), tempDir, open)
		}

		/**
		 * The prebuilt libraries in [context]'s assets under [ASSET_DIR], or null if the APK has none or
		 * they were built at another format. Reads the manifest, and on its first call in the process
		 * deletes the temporary files an import killed part-way left, so never call it on the main thread.
		 */
		fun fromAssets(context: Context): PrebuiltLibraries? {
			val assets = context.assets
			val manifest =
				try {
					assets.open("$ASSET_DIR/$MANIFEST").bufferedReader().use { it.readText() }
				} catch (_: FileNotFoundException) {
					log.info("No prebuilt libraries in this build")
					return null
				}
			Brotli4jLoader.ensureAvailability()
			val tempDir = File(context.cacheDir, ASSET_DIR)
			synchronized(this) {
				// Once per process, before any import: later calls must not delete a running import's file.
				if (!tempSwept) tempDir.listFiles().orEmpty().forEach { it.delete() }
				tempSwept = true
			}
			return parse(manifest, JvmSymbolIndex.FORMAT_VERSION, tempDir) { file ->
				BrotliInputStream(assets.open("$ASSET_DIR/$file"))
			}
		}
	}
}
