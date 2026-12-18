package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Builds the prebuilt library files CoGo ships (ADFA-7441) with the app's own scanner and index, under
 * Robolectric, since the index runs on Android's SQLite. The Gradle task `generatePrebuiltJvmSymbols` runs
 * it with [JAR_LIST] (a file naming one JAR per line, each in the `jars` directory beside it) and [OUT_DIR];
 * any other test run skips it.
 *
 * Each distinct content identity is scanned once and exported to `<hex>.db` in [OUT_DIR], and
 * [PrebuiltLibraries.MANIFEST] lists each as `identity<TAB><hex>.db.br<TAB>rows`: the build compresses each
 * file to that name. A JAR whose identity is a path identity (an unreadable zip), or that fails to scan,
 * fails the build: shipped without it, every phone would scan it.
 */
@RunWith(RobolectricTestRunner::class)
class PrebuiltLibrariesGenerator {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	@Test
	fun generate() {
		val list = System.getProperty(JAR_LIST)
		val outDir = System.getProperty(OUT_DIR)
		assumeTrue("Run by generatePrebuiltJvmSymbols only", list != null && outDir != null)
		val out =
			File(outDir!!).apply {
				deleteRecursively()
				mkdirs()
			}
		val listFile = File(list!!)
		val jars =
			listFile
				.readLines()
				.filter { it.isNotBlank() }
				.map { File(listFile.parentFile, "jars/$it") }
				.sortedBy { it.path }

		val failures = mutableListOf<String>()
		val manifest = StringBuilder(PrebuiltLibraries.MANIFEST_HEADER).append("\nformat ${JvmSymbolIndex.FORMAT_VERSION}\n")
		context.deleteDatabase(DB_NAME)
		runBlocking {
			SQLiteIndex(
				descriptor = JvmSymbolDescriptor,
				context = context,
				dbName = DB_NAME,
				formatVersion = JvmSymbolIndex.FORMAT_VERSION,
				writeSettings = IndexWriteSettings.BULK,
				contentIdentity = true,
			).use { index ->
				val links = jars.map { PathLink(it.path, "build", JarContentIdentity.identityOf(it)) }
				index.linkPaths(links, 0L)
				for (link in links.distinctBy { it.identity }) {
					if (!link.identity.startsWith(JarContentIdentity.CONTENT_PREFIX)) {
						failures += "${link.path}: no content identity"
						continue
					}
					val name = link.identity.removePrefix(JarContentIdentity.CONTENT_PREFIX)
					val rows =
						try {
							val entries = CombinedJarScanner.scan(File(link.path).toPath(), link.identity)
							index.insertSource(link.identity, link.identity, entries)
							index.exportSource(link.identity, File(out, "$name.db"))
						} catch (e: Exception) {
							failures += "${link.path}: $e"
							continue
						}
					manifest.append("${link.identity}\t$name.db.br\t$rows\n")
				}
			}
		}
		context.deleteDatabase(DB_NAME)
		check(failures.isEmpty()) { "Failed to prebuild ${failures.size} libraries:\n" + failures.joinToString("\n") }
		File(out, PrebuiltLibraries.MANIFEST).writeText(manifest.toString())
	}

	companion object {
		/** System property naming a file that lists the JARs to prebuild, one path per line. */
		const val JAR_LIST = "prebuilt.jarList"

		/** System property naming the directory the files and manifest are written to. */
		const val OUT_DIR = "prebuilt.outDir"

		private const val DB_NAME = "prebuilt_generator.db"
	}
}
