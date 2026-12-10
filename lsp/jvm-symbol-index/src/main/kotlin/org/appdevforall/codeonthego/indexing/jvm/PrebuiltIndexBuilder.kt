package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.slf4j.LoggerFactory
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

/**
 * Builds the JVM library index from the libraries CoGo ships prebuilt while CoGo installs its assets
 * (ADFA-7441), so the first project opened finds them indexed instead of importing each while it scans
 * the rest.
 *
 * The build writes a new database under a temporary name with [IndexWriteSettings.BUILD]: each library in
 * one transaction, with no journal on disk and no sync, its rows inserted before the table's indexes are
 * created. It pins every library it imports, so pruning keeps them, and only once all are in does it give
 * the file the index's name. A build that is killed leaves only the temporary file, which the next build
 * deletes. A library that fails to import is left out; the index imports or scans it when a project needs it.
 */
object PrebuiltIndexBuilder {
	private val log = LoggerFactory.getLogger(PrebuiltIndexBuilder::class.java)

	/** Appended to the index's database name for the file a build writes. */
	const val BUILDING_SUFFIX = ".building"

	/**
	 * Builds database [dbName] from [libraries] and returns how many libraries it imported. Does nothing
	 * and returns 0 when [dbName] already exists: it may hold projects' own libraries, and the index imports
	 * any shipped library it lacks when a project needs it.
	 */
	suspend fun build(
		context: Context,
		libraries: PrebuiltLibraries,
		dbName: String = JvmSymbolIndex.DB_NAME_DEFAULT,
	): Int =
		withContext(Dispatchers.IO) {
			val target = context.getDatabasePath(dbName)
			if (target.exists()) {
				log.info("{} exists; not building it from the prebuilt libraries", dbName)
				return@withContext 0
			}
			val tempName = dbName + BUILDING_SUFFIX
			val temp = context.getDatabasePath(tempName)
			SQLiteDatabase.deleteDatabase(temp)
			try {
				val started = System.nanoTime()
				var imported = 0
				JvmSymbolIndex
					.createSqliteIndex(
						context,
						tempName,
						JvmSymbolIndex.INDEX_NAME_LIBRARY,
						contentIdentity = true,
						writeSettings = IndexWriteSettings.BUILD,
					).use { index ->
						index.withoutTableIndexes {
							for (library in libraries.all.sortedByDescending { it.rows }) {
								ensureActive()
								try {
									libraries.importInto(index, library.identity)
									index.setPinned(library.identity, libraries.bundle)
									imported++
								} catch (e: CancellationException) {
									throw e
								} catch (e: Exception) {
									log.warn("Prebuilt library {} not imported; a project needing it imports or scans it", library.file, e)
								}
							}
						}
						index.optimize()
					}
				// A link, unlike a rename, never replaces a database something opened meanwhile.
				try {
					Files.createLink(target.toPath(), temp.toPath())
				} catch (_: FileAlreadyExistsException) {
					log.info("{} appeared while it was built; keeping it", dbName)
					return@withContext 0
				}
				log.info("Built {} from {} prebuilt libraries in {} ms", dbName, imported, (System.nanoTime() - started) / 1_000_000)
				imported
			} finally {
				SQLiteDatabase.deleteDatabase(temp)
			}
		}
}
