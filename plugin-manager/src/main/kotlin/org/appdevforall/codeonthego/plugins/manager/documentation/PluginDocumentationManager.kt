package org.appdevforall.codeonthego.plugins.manager.documentation

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.manager.pluginCategory
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.BrotliDictionaryCodec
import org.appdevforall.codeonthego.utils.expectsCompressionDictionary
import org.appdevforall.codeonthego.utils.loadCompressionDictionary
import org.appdevforall.codeonthego.utils.openDatabaseKeepingFile
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * Manages plugin documentation by writing into the main documentation.db.
 * Plugin entries are stored in the existing tooltip tables (see PluginTooltipTables.kt),
 * differentiated by a "plugin_<pluginId>" category prefix so they never conflict with
 * built-in documentation.
 */
class PluginDocumentationManager(
	private val context: Context,
) {
	companion object {
		private const val TAG = "PluginDocManager"

		private const val TIER3_PREFS = "plugin_tier3_docs"

		// Bumped whenever previously written Tier 3 rows can no longer be read as they are.
		// 1 was plain brotli; 2 compresses against the database's shared dictionary (ADFA-5240).
		private const val TIER3_COMPRESSION_GENERATION = 2

		// Aggregate cap on the payload bytes staged in memory before the insert transaction
		// opens. Tier3AssetWalker caps each asset at 10 MiB but nothing bounded the sum, and
		// enough valid assets would exhaust the heap -- as an OutOfMemoryError, which escapes
		// catch (Exception). A small multiple of the per-asset cap: past it, the whole install
		// fails rather than committing a subset of the plugin's documents.
		private const val MAX_STAGED_BYTES = 32L * 1024L * 1024L
	}

	private val databaseName = "documentation.db"

	@VisibleForTesting
	internal suspend fun getPluginDatabase(): SQLiteDatabase? =
		withContext(Dispatchers.IO) {
			try {
				val dbFile = context.getDatabasePath(databaseName)
				if (!dbFile.exists()) {
					Log.w(TAG, "documentation.db not yet available at: ${dbFile.absolutePath}")
					return@withContext null
				}
				// Two writes before any check, into a file an installer may be copying, unless asked
				// not to. Without NO_LOCALIZED_COLLATORS, a read-write open creates android_metadata,
				// which the shipped file lacks, and writes the locale into it; documentation.db uses no
				// localized collation. Without a journal mode, Android 9 switches the shipped file from
				// its rollback journal to WAL. TRUNCATE is AOSP's default, which stock Android 10 and later
				// use here. Setting it keeps a device with another default or WAL flags the same. A file
				// an earlier build left in WAL is switched back by the first open with no other connection.
				// Read-write, not read-only, so a check can roll back a hot journal.
				openDatabaseKeepingFile(
					dbFile.absolutePath,
					SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
					journalMode = "TRUNCATE",
				).also(::disableSecureDelete)
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Failed to open documentation.db for plugin writes", e)
				null
			}
		}

	// Zeroing deleted rows costs extra writes inside the transaction that holds documentation.db's
	// write lock, stalling WebServer's readers, and protects nothing: the file holds CoGo's help and
	// plugins' shipped documentation (ADFA-7465). The setting is per connection, so set it on each open.
	@VisibleForTesting
	internal fun disableSecureDelete(db: SQLiteDatabase) {
		try {
			val value = db.compileStatement("PRAGMA secure_delete = OFF").use { it.simpleQueryForLong() }
			if (value != 0L) Log.w(TAG, "PRAGMA secure_delete = OFF left secure_delete at $value")
		} catch (e: Exception) {
			Log.w(TAG, "Could not turn off secure_delete on documentation.db", e)
		}
	}

	/**
	 * Initialize plugin documentation system.
	 * Also cleans up the legacy plugin_documentation.db if present.
	 */
	suspend fun initialize() =
		withContext(Dispatchers.IO) {
			val legacyDb = context.getDatabasePath("plugin_documentation.db")
			if (legacyDb.exists()) {
				if (legacyDb.delete()) {
					Log.d(TAG, "Removed legacy plugin_documentation.db")
				} else {
					Log.w(TAG, "Failed to remove legacy plugin_documentation.db")
				}
			}
			Log.d(TAG, "Plugin documentation system initialized")
		}

	/**
	 * Install documentation from a plugin into documentation.db.
	 */
	suspend fun installPluginDocumentation(
		pluginId: String,
		plugin: DocumentationExtension,
	): Boolean =
		withContext(Dispatchers.IO) {
			if (!plugin.onDocumentationInstall()) {
				Log.d(TAG, "Plugin $pluginId declined documentation installation")
				return@withContext false
			}

			val db = getPluginDatabase()
			if (db == null) {
				Log.w(TAG, "Cannot install documentation for $pluginId - database not available")
				return@withContext false
			}

			val entries = plugin.getTooltipEntries()

			if (entries.isEmpty()) {
				Log.d(TAG, "Plugin $pluginId has no tooltip entries")
				db.close()
				return@withContext true
			}

			Log.d(TAG, "Installing ${entries.size} tooltip entries for plugin $pluginId")

			db.beginTransaction()
			try {
				val disclaimer = context.getString(R.string.plugin_documentation_third_party_disclaimer)
				writePluginTooltips(db, pluginCategory(pluginId), entries.map { tooltipRow(pluginId, it, disclaimer) })

				db.setTransactionSuccessful()
				Log.d(TAG, "Successfully installed documentation for plugin $pluginId")
				true
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Failed to install documentation for plugin $pluginId", e)
				false
			} finally {
				db.endTransaction()
				db.close()
			}
		}

	/**
	 * Remove all documentation for a plugin from documentation.db.
	 */
	suspend fun removePluginDocumentation(
		pluginId: String,
		plugin: DocumentationExtension? = null,
	): Boolean =
		withContext(Dispatchers.IO) {
			try {
				plugin?.onDocumentationUninstall()
			} catch (e: Throwable) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Plugin onDocumentationUninstall() threw during removal: $pluginId", e)
			}

			val db = getPluginDatabase()
			if (db == null) {
				Log.w(TAG, "Cannot remove documentation for $pluginId - database not available")
				return@withContext false
			}

			db.beginTransaction()
			try {
				removePluginTooltips(db, pluginCategory(pluginId))
				db.setTransactionSuccessful()
				Log.d(TAG, "Successfully removed documentation for plugin $pluginId")
				true
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Failed to remove documentation for plugin $pluginId", e)
				false
			} finally {
				db.endTransaction()
				db.close()
			}
		}

	/**
	 * Install Tier 3 documentation (full help pages) contributed by a plugin.
	 *
	 * Walks the plugin-declared asset subdirectory, compresses each file per
	 * the existing ContentTypes.compression column, chunks blobs at 1 MB to
	 * match WebServer's read loop, and inserts everything under the reserved
	 * path namespace "plugin/<pluginId>/..." inside a single transaction.
	 *
	 * Brotli assets are compressed against the database's own shared dictionary
	 * (ADFA-5240), so every brotli row in Content -- contributed here or built
	 * offline -- decodes the same way. The dictionary is read from the database
	 * being written, which keeps content and dictionary version-locked: replacing
	 * documentation.db drops these rows, and they are reinstalled against the new
	 * file's dictionary.
	 */
	suspend fun installPluginTier3Documentation(
		pluginId: String,
		plugin: DocumentationExtension,
		pluginApkPath: String,
	): Boolean =
		withContext(Dispatchers.IO) {
			val assetPath = plugin.getTier3DocsAssetPath()
			if (assetPath.isNullOrBlank()) {
				return@withContext true
			}

			val pluginAssets =
				try {
					openPluginOnlyAssets(pluginApkPath)
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.e(TAG, "Failed to open plugin APK assets for $pluginId", e)
					return@withContext false
				}

			val db = getPluginDatabase()
			if (db == null) {
				Log.w(TAG, "Cannot install Tier 3 docs for $pluginId - database not available")
				pluginAssets.close()
				return@withContext false
			}

			// Three outcomes, and only one of them is "write plain rows".
			//
			// A dictionary: compress against it. No dictionary in a database that never declared
			// one: plain, which is what its reader expects. But a database that *should* have a
			// usable dictionary and does not is damaged, not plain -- writing plain rows into it
			// would leave them undecodable once the dictionary row is repaired in place, with no
			// missing-rows check to catch them, since repairing a row does not drop this plugin's.
			// A throw means the answer is merely unavailable right now. The last two both defer to
			// the next activation rather than guessing.
			//
			// Closing runs through finally, not the catch: toDirectByteBuffer and Cursor.getBlob
			// can raise OutOfMemoryError, which is an Error and would slip past catch(Exception),
			// leaking a read-write handle on documentation.db and the plugin's AssetManager.
			var codecLoaded = false
			val codec =
				try {
					val dictionary = loadCompressionDictionary(db)
					if (dictionary == null && expectsCompressionDictionary(db)) {
						Log.e(
							TAG,
							"Database declares a compression dictionary but has no usable one; " +
								"deferring Tier 3 install for $pluginId rather than writing plain rows",
						)
						return@withContext false
					}
					BrotliDictionaryCodec(dictionary).also { codecLoaded = true }
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.e(TAG, "Cannot read the compression dictionary; deferring Tier 3 install for $pluginId", e)
					return@withContext false
				} finally {
					if (!codecLoaded) {
						db.close()
						pluginAssets.close()
					}
				}

			val resolver = ExtensionToContentTypeResolver()
			var skipped = 0

			val installed =
				try {
					// Force the encoder's prepared dictionary to be built now rather than on the
					// first compressed asset, and surface a missing brotli native as an IOException
					// before any asset is walked. Inside this try because warmUp can throw, and a
					// throw must close db and pluginAssets through the finally below and fail the
					// install normally rather than leak both handles.
					codec.warmUp()

					// Compress before the transaction, not inside it: quality 11 on assets of up
					// to 10 MB each is seconds of CPU per asset, and an open write transaction
					// holds documentation.db's exclusive lock, stalling WebServer's readers for
					// all of it. Only the delete and inserts need the lock. The cost is holding
					// every compressed payload in memory at once -- the same bytes the inserts
					// below hand to SQLite -- bounded by MAX_STAGED_BYTES.
					val prepared = ArrayList<PreparedTier3Row>()
					var stagedBytes = 0L
					var overLimit = false
					for (asset in Tier3AssetWalker.walk(pluginAssets, assetPath)) {
						val ext = asset.relativePath.substringAfterLast('.', "")
						if (ext.isEmpty()) {
							Log.w(TAG, "Skipping Tier 3 asset without extension: ${asset.relativePath}")
							skipped++
							continue
						}
						val row = resolver.resolve(db, ext)
						if (row == null) {
							Log.w(TAG, "No ContentType for .$ext (${asset.relativePath}); skipping")
							skipped++
							continue
						}

						// Validated before compressing: quality 11 on a large asset is seconds of work, and
						// an asset about to be rejected for its path should not cost any of it.
						val safeRelative =
							try {
								normalizeLocalDocumentationPath(asset.relativePath)
							} catch (e: IllegalArgumentException) {
								Log.w(TAG, "Skipping Tier 3 asset with invalid path '${asset.relativePath}': ${e.message}")
								skipped++
								continue
							}

						val payload =
							if (row.compression == "brotli") {
								codec.compress(asset.bytes)
							} else {
								asset.bytes
							}

						if (stagedBytes + payload.size > MAX_STAGED_BYTES) {
							overLimit = true
							break
						}
						stagedBytes += payload.size
						prepared.add(PreparedTier3Row("plugin/$pluginId/$safeRelative", payload, row.id))
					}

					if (overLimit) {
						// Skipping the overflow and committing what fit would delete every existing
						// row and record the subset as current -- the dropped documents would then
						// never be reinstalled, since verification trusts the generation marker.
						// Fail before any delete instead; existing rows and the generation stay as
						// they are, and the install retries on the plugin's next activation.
						Log.e(
							TAG,
							"Tier 3 assets for plugin $pluginId exceed the $MAX_STAGED_BYTES byte " +
								"staging limit; failing the install rather than committing a subset",
						)
						false
					} else if (prepared.isEmpty() && skipped > 0) {
						// Deleting this plugin's existing rows and committing would destroy content
						// that was serving and replace it with nothing, then record that as a
						// successful install. Leave the rows untouched instead: the plugin ships
						// assets this build cannot type, which is a packaging problem to surface,
						// not one to apply.
						Log.e(
							TAG,
							"Every Tier 3 asset for plugin $pluginId was skipped ($skipped); " +
								"leaving its existing content in place",
						)
						false
					} else {
						db.beginTransaction()
						removePluginTier3Internal(db, pluginId)
						for (prep in prepared) {
							insertContentChunked(db, prep.path, prep.payload, prep.contentTypeId)
						}
						db.setTransactionSuccessful()
						Log.d(TAG, "Installed ${prepared.size} Tier 3 documents for plugin $pluginId (skipped=$skipped)")
						true
					}
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.e(TAG, "Failed to install Tier 3 docs for plugin $pluginId", e)
					false
				} finally {
					try {
						if (db.inTransaction()) {
							db.endTransaction()
						}
					} finally {
						db.close()
						pluginAssets.close()
					}
				}

			// Stamped only once the rows are durably committed: setTransactionSuccessful above marks
			// intent, endTransaction is what commits, and the marker is written with commit() rather
			// than apply(), so it lands on disk immediately. Recording it inside the transaction would
			// let a process death in between leave generation 2 standing against rows that then rolled
			// back -- and since the rollback restores the legacy plain rows this install had deleted,
			// the next verify would see rows present at the current generation and skip the reinstall
			// those rows need. Still inside this function rather than in
			// verifyAndRecreateTier3Documentation, though: this one is public, and a caller that wrote
			// generation-2 rows without stamping them would be re-detected as stale and recompressed
			// on every activation from then on.
			if (installed) {
				recordInstalledGeneration(pluginId)
			}
			installed
		}

	/**
	 * Remove all Tier 3 documentation rows owned by the given plugin.
	 */
	suspend fun removePluginTier3Documentation(pluginId: String): Boolean =
		withContext(Dispatchers.IO) {
			val db = getPluginDatabase() ?: return@withContext false
			val removed =
				try {
					db.beginTransaction()
					val deleted = removePluginTier3Internal(db, pluginId)
					db.setTransactionSuccessful()
					Log.d(TAG, "Removed $deleted Tier 3 rows for plugin $pluginId")
					true
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.e(TAG, "Failed to remove Tier 3 docs for plugin $pluginId", e)
					false
				} finally {
					try {
						if (db.inTransaction()) {
							db.endTransaction()
						}
					} finally {
						db.close()
					}
				}

			// Same ordering as the install path: the marker only describes rows that actually
			// committed. This direction fails safe -- a marker cleared against rows that rolled back
			// just costs one redundant reinstall -- but the two paths reading differently is how the
			// install path's version got written the wrong way round in the first place.
			if (removed) {
				forgetInstalledGeneration(pluginId)
			}
			removed
		}

	/**
	 * Verify that Tier 3 content exists for this plugin, and was written the way the current
	 * build reads it; reinstall if either is untrue. Mirrors [verifyAndRecreateDocumentation]
	 * for the Tier 1/2 pipeline.
	 */
	suspend fun verifyAndRecreateTier3Documentation(
		pluginId: String,
		plugin: DocumentationExtension,
		pluginApkPath: String,
	): Boolean =
		withContext(Dispatchers.IO) {
			if (plugin.getTier3DocsAssetPath().isNullOrBlank()) {
				return@withContext true
			}
			if (!isDatabaseAvailable()) {
				Log.d(TAG, "documentation.db not available yet for Tier 3 verify of $pluginId")
				return@withContext false
			}
			val installed = pluginTier3State(pluginId)
			if (installed == null) {
				Log.w(TAG, "Cannot check Tier 3 docs for $pluginId; not writing to documentation.db now")
				return@withContext false
			}
			if (installed && installedGeneration(pluginId) == TIER3_COMPRESSION_GENERATION) {
				Log.d(TAG, "Tier 3 docs already present for $pluginId")
				return@withContext true
			}
			Log.d(TAG, "Tier 3 docs missing or stale for $pluginId, installing...")
			installPluginTier3Documentation(pluginId, plugin, pluginApkPath)
		}

	/**
	 * The compression generation [pluginId]'s Tier 3 rows were last written at, or 0 for rows
	 * this build has never written.
	 *
	 * Rows written before [TIER3_COMPRESSION_GENERATION] are plain brotli, which WebServer no
	 * longer accepts from a database that declares a dictionary. They are not detectable from the
	 * rows themselves -- the schema is owned by OfflineDocumentationTools and has no column to
	 * mark them with, and probing by decode is exactly the guesswork ADFA-5240 removes -- so the
	 * generation is tracked here instead.
	 *
	 * Only needed when documentation.db survives an app upgrade. Replacing that file drops every
	 * plugin row with it, and the missing-rows check above already covers that case.
	 */
	private fun installedGeneration(pluginId: String): Int = tier3Preferences().getInt(pluginId, 0)

	// commit(), not apply(): this already runs on Dispatchers.IO, and losing the write to a process
	// death would delete and recompress every one of the plugin's assets at quality 11 next launch.
	private fun recordInstalledGeneration(pluginId: String) {
		// A dropped write recreates the exact loop commit() was chosen to avoid -- the next
		// activation reads the 0 default and recompresses everything, and again after that -- so
		// say so rather than discarding the result.
		if (!tier3Preferences().edit().putInt(pluginId, TIER3_COMPRESSION_GENERATION).commit()) {
			Log.w(TAG, "Could not record the Tier 3 compression generation for $pluginId; it will reinstall next activation")
		}
	}

	private fun forgetInstalledGeneration(pluginId: String) {
		if (!tier3Preferences().edit().remove(pluginId).commit()) {
			Log.w(TAG, "Could not clear the Tier 3 compression generation for $pluginId")
		}
	}

	private fun tier3Preferences(): SharedPreferences = context.getSharedPreferences(TIER3_PREFS, Context.MODE_PRIVATE)

	/**
	 * Check if any Tier 3 content rows exist for this plugin. False too when the check cannot tell:
	 * see [pluginTier3State].
	 */
	suspend fun isPluginTier3DocumentationInstalled(pluginId: String): Boolean = pluginTier3State(pluginId) == true

	/** As [pluginDocumentationState], for [pluginId]'s Tier 3 rows. */
	private suspend fun pluginTier3State(pluginId: String): Boolean? =
		withContext(Dispatchers.IO) {
			val db = getPluginDatabase() ?: return@withContext null
			try {
				val prefix = "plugin/$pluginId"
				db
					.rawQuery(
						"SELECT 1 FROM Content WHERE path = ? OR path LIKE ? ESCAPE '\\' LIMIT 1",
						arrayOf(prefix, "${escapeLike(prefix)}/%"),
					).use { cursor -> cursor.moveToFirst() }
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Failed to probe Tier 3 installation for $pluginId", e)
				null
			} finally {
				db.close()
			}
		}

	/**
	 * Build an AssetManager that sees ONLY the plugin APK, so walking a top-level
	 * asset directory cannot pick up collisions with the host app's assets.
	 */
	private fun openPluginOnlyAssets(pluginApkPath: String): AssetManager {
		@Suppress("DEPRECATION")
		val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
		val addAssetPath = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
		val cookie = addAssetPath.invoke(am, pluginApkPath) as? Int ?: 0
		if (cookie == 0) {
			throw IllegalStateException("addAssetPath returned 0 for $pluginApkPath")
		}
		return am
	}

	private fun removePluginTier3Internal(
		db: SQLiteDatabase,
		pluginId: String,
	): Int {
		val prefix = "plugin/$pluginId"
		return db.delete(
			"Content",
			"path = ? OR path LIKE ? ESCAPE '\\'",
			arrayOf(prefix, "${escapeLike(prefix)}/%"),
		)
	}

	private fun insertContentChunked(
		db: SQLiteDatabase,
		basePath: String,
		payload: ByteArray,
		contentTypeId: Long,
	) {
		val chunkSize = 1024 * 1024
		if (payload.size < chunkSize) {
			insertContentRow(db, basePath, payload, contentTypeId)
			return
		}

		var offset = 0
		var fragment = 0
		while (offset < payload.size) {
			val end = minOf(offset + chunkSize, payload.size)
			val slice = payload.copyOfRange(offset, end)
			val path = if (fragment == 0) basePath else "$basePath-$fragment"
			insertContentRow(db, path, slice, contentTypeId)
			offset = end
			fragment++
		}
		if (payload.size % chunkSize == 0) {
			insertContentRow(db, "$basePath-$fragment", ByteArray(0), contentTypeId)
		}
	}

	private fun insertContentRow(
		db: SQLiteDatabase,
		path: String,
		blob: ByteArray,
		contentTypeId: Long,
	) {
		val values =
			ContentValues().apply {
				put("path", path)
				put("content", blob)
				put("contentTypeID", contentTypeId)
				put("languageId", 1)
			}
		db.insertOrThrow("Content", null, values)
	}

	private fun escapeLike(value: String): String =
		value
			.replace("\\", "\\\\")
			.replace("%", "\\%")
			.replace("_", "\\_")

	private fun normalizeLocalDocumentationPath(path: String): String {
		val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
		require(segments.none { it == ".." }) {
			"Documentation paths must not contain '..' segments: $path"
		}
		return segments.joinToString("/")
	}

	private fun tooltipRow(
		pluginId: String,
		entry: PluginTooltipEntry,
		disclaimer: String,
	): PluginTooltipRow =
		PluginTooltipRow(
			tag = entry.tag,
			summary = entry.summary + disclaimer,
			detail = if (entry.detail.isNotBlank()) entry.detail + disclaimer else "",
			buttons =
				entry.buttons.sortedBy { it.order }.map { button ->
					PluginTooltipButtonRow(button.description, resolvePluginButtonUri(pluginId, button.uri, button.directPath))
				},
		)

	private fun resolvePluginButtonUri(
		pluginId: String,
		rawUri: String,
		directPath: Boolean,
	): String {
		if (rawUri.isEmpty()) return rawUri
		if (rawUri.contains("://")) return rawUri
		val absolute = directPath || rawUri.startsWith("/")
		val normalized = normalizeLocalDocumentationPath(rawUri.trimStart('/'))
		return if (absolute) normalized else "plugin/$pluginId/$normalized"
	}

	/**
	 * Check if the plugin documentation database is accessible.
	 */
	suspend fun isDatabaseAvailable(): Boolean =
		withContext(Dispatchers.IO) {
			context.getDatabasePath(databaseName).exists()
		}

	/**
	 * Check if documentation for a specific plugin exists in documentation.db. False too when the
	 * check cannot tell: see [pluginDocumentationState].
	 */
	suspend fun isPluginDocumentationInstalled(pluginId: String): Boolean = pluginDocumentationState(pluginId) == true

	/**
	 * Whether [pluginId]'s tooltips are in documentation.db, or null when the file cannot be opened or
	 * the check fails. An installer rewriting the file in place is the likely cause (ADFA-7399), so the
	 * verify calls write nothing then: rows written into a file mid-copy could leave the new one
	 * damaged. The next verify, at the next app start or plugin activation, installs them. This
	 * narrows the window rather than closing it: a check can also succeed on a part-copied file and
	 * answer missing, and a removal writes with no check. Replacing the file atomically instead of
	 * rewriting it in place (ADFA-7288) closes it, if it also clears a leftover -journal or -wal,
	 * which SQLite pairs with whatever file then has the name.
	 */
	private suspend fun pluginDocumentationState(pluginId: String): Boolean? =
		withContext(Dispatchers.IO) {
			val db = getPluginDatabase() ?: return@withContext null

			try {
				// use closes the cursor when the query throws too, as one mid-copy can.
				db
					.rawQuery(
						"SELECT COUNT(*) FROM TooltipCategories WHERE category = ?",
						arrayOf(pluginCategory(pluginId)),
					).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) > 0 }
			} catch (e: Exception) {
				if (e is CancellationException) throw e
				Log.e(TAG, "Failed to check plugin documentation for $pluginId", e)
				null
			} finally {
				db.close()
			}
		}

	/**
	 * Verify and recreate plugin documentation if missing.
	 */
	suspend fun verifyAndRecreateDocumentation(
		pluginId: String,
		plugin: DocumentationExtension,
	): Boolean =
		withContext(Dispatchers.IO) {
			if (!isDatabaseAvailable()) {
				Log.d(TAG, "documentation.db not available yet for $pluginId, skipping")
				return@withContext false
			}

			when (pluginDocumentationState(pluginId)) {
				null -> {
					Log.w(TAG, "Cannot check plugin documentation for $pluginId; not writing to documentation.db now")
					return@withContext false
				}

				false -> {
					Log.d(TAG, "Plugin documentation missing for $pluginId, recreating...")
					return@withContext installPluginDocumentation(pluginId, plugin)
				}

				true -> {}
			}

			Log.d(TAG, "Plugin documentation already exists for $pluginId")
			true
		}

	/**
	 * Verify and recreate documentation for all plugins that support it.
	 */
	suspend fun verifyAllPluginDocumentation(plugins: Map<String, DocumentationExtension>): Int =
		withContext(Dispatchers.IO) {
			if (plugins.isEmpty()) return@withContext 0

			if (!isDatabaseAvailable()) {
				Log.d(TAG, "documentation.db not available yet, skipping verification")
				return@withContext 0
			}

			var recreatedCount = 0

			for ((pluginId, plugin) in plugins) {
				try {
					when (pluginDocumentationState(pluginId)) {
						null -> {
							Log.w(TAG, "Cannot check documentation for plugin $pluginId; not writing to documentation.db now")
						}

						false -> {
							Log.d(TAG, "Recreating missing documentation for plugin: $pluginId")
							if (installPluginDocumentation(pluginId, plugin)) {
								recreatedCount++
							}
						}

						true -> {}
					}
				} catch (e: Throwable) {
					if (e is CancellationException) throw e
					Log.e(TAG, "Failed to verify/recreate documentation for $pluginId", e)
				}
			}

			if (recreatedCount > 0) {
				Log.i(TAG, "Recreated documentation for $recreatedCount plugins")
			}

			recreatedCount
		}
}

// One Tier 3 asset ready to insert, compressed outside the write transaction so the
// exclusive lock is never held through a quality-11 encode.
private class PreparedTier3Row(
	val path: String,
	val payload: ByteArray,
	val contentTypeId: Long,
)
