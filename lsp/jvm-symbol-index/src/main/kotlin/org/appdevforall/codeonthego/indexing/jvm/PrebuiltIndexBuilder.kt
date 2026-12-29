package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Builds the JVM library index from the libraries CoGo ships prebuilt while CoGo installs its assets
 * (ADFA-7441), so the first project opened finds them indexed instead of importing each while it scans
 * the rest.
 *
 * The build writes a new database under a temporary name with [IndexWriteSettings.BUILD]: each library in
 * one transaction, with no journal on disk and no sync, and the table's indexes created once every row is
 * in. It pins every library it imports, so pruning keeps them, and only once all are in, and the file is
 * synced to disk, does it give the file the index's name. A build that is killed leaves only the temporary
 * file, which the next build deletes. A library that fails to import is left out and passed to
 * `onLibraryFailure`; the index imports or scans it when a project needs it. A build that imports nothing
 * leaves no index.
 *
 * Cancellation takes effect between libraries: each library's import is one transaction.
 */
object PrebuiltIndexBuilder {
	private val log = LoggerFactory.getLogger(PrebuiltIndexBuilder::class.java)

	/** Appended to the index's database name for the file a build writes. */
	const val BUILDING_SUFFIX = ".building"

	/**
	 * Builds database [dbName] from [libraries] and returns how many libraries it imported, calling
	 * [onLibraryFailure] for each library that failed to import. An exception [onLibraryFailure] throws is
	 * logged, and the build goes on.
	 *
	 * A database already at [dbName] is deleted first: the build runs while CoGo installs its assets, before
	 * any project opens the index, so one there was left by an earlier setup, such as an installation that
	 * failed after the build and is being retried, and may be stale. An index created while the build runs
	 * is kept, though, and the build then discarded.
	 */
	suspend fun build(
		context: Context,
		libraries: PrebuiltLibraries,
		dbName: String = JvmSymbolIndex.DB_NAME_DEFAULT,
		onLibraryFailure: (PrebuiltLibraries.Library, Exception) -> Unit = { _, _ -> },
	): Int =
		withContext(Dispatchers.IO) {
			val target = context.getDatabasePath(dbName)
			if (target.exists()) log.info("Replacing {}, which an earlier setup left", dbName)
			// With the files beside it, which would otherwise apply to the one built.
			SQLiteIndex.deleteDatabaseFiles(target)
			val tempName = dbName + BUILDING_SUFFIX
			val temp = context.getDatabasePath(tempName)
			SQLiteIndex.deleteDatabaseFiles(temp)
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
								// A failing report must not end the build.
								try {
									onLibraryFailure(library, e)
								} catch (reportFailure: Exception) {
									log.warn("Could not report that {} was not imported", library.file, reportFailure)
								}
							}
						}
						index.createTableIndexes()
						index.optimize()
					}
				if (imported == 0) {
					log.warn("No prebuilt library imported; not building {}", dbName)
					return@withContext 0
				}
				// Written without syncs: make it durable before it becomes the index.
				FileChannel.open(temp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
				// Android denies apps hard links in their data (SELinux), so the file is renamed, which would
				// replace an index created since the build started: keep that one instead. No project can open
				// the index during the install, so the time between the check and the rename does not matter.
				if (target.exists()) {
					log.info("{} appeared while it was built; keeping it", dbName)
					return@withContext 0
				}
				Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
				log.info("Built {} from {} prebuilt libraries in {} ms", dbName, imported, (System.nanoTime() - started) / 1_000_000)
				imported
			} finally {
				SQLiteIndex.deleteDatabaseFiles(temp)
			}
		}
}
