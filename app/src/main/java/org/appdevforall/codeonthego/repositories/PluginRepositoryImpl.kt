package org.appdevforall.codeonthego.repositories

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.plugins.PluginInfo
import org.appdevforall.codeonthego.plugins.PluginMetadata
import org.appdevforall.codeonthego.plugins.manager.core.PluginBuildFiles
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import org.appdevforall.codeonthego.plugins.manager.loaders.toPluginMetadata
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import java.io.File
import java.io.FileNotFoundException

/**
 * Implementation of PluginRepository
 * Handles all plugin-related data operations
 *
 * [recordLoadFailures] runs after each load, still holding the load lock unless the wait for it ran
 * out (see [PluginManager.whileNotLoading]), and after an enable, which
 * activates the plugin and so clears or replaces its failure. [forgetLoadFailure] runs after an
 * uninstall, or an install that failed and left no file of the plugin. So the error bar stops naming a
 * plugin the user fixed or removed here (ADFA-7383).
 */
class PluginRepositoryImpl(
	private val pluginManagerProvider: () -> PluginManager?,
	private val pluginsDir: File,
	private val recordLoadFailures: suspend (PluginManager) -> Unit = {},
	private val forgetLoadFailure: (pluginId: String) -> Unit = {},
) : PluginRepository {
	private companion object {
		private const val TAG = "PluginRepository"
		private const val README_PAGE = "readme.html"
	}

	private val pluginManager: PluginManager?
		get() = pluginManagerProvider()

	override suspend fun getAllPlugins(): Result<List<PluginInfo>> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				manager.getAllPlugins()
			}.onFailure { exception ->
				Log.e(TAG, "Failed to get all plugins", exception)
			}
		}

	override suspend fun enablePlugin(pluginId: String): Result<Boolean> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				val enabled = manager.enablePlugin(pluginId)
				// Under the lock: a load under way has dropped failures it has not yet found again.
				manager.whileNotLoading { recordLoadFailures(manager) }
				enabled
			}.onFailure { exception ->
				// The plugin may be on by now, so a caller cancelled during the wait is not a failure.
				if (exception is CancellationException) throw exception
				Log.e(TAG, "Failed to enable plugin: $pluginId", exception)
			}
		}

	override suspend fun disablePlugin(pluginId: String): Result<Boolean> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				val result = manager.disablePlugin(pluginId)
				result
			}.onFailure { exception ->
				Log.e(TAG, "Failed to disable plugin: $pluginId", exception)
			}
		}

	override suspend fun uninstallPlugin(pluginId: String): Result<Boolean> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")

				Log.d(TAG, "Uninstalling plugin: $pluginId")
				// A load already under way could otherwise load the plugin again after it was removed.
				manager.whileNotLoading { manager.uninstallPlugin(pluginId) }.also { if (it) forgetLoadFailure(pluginId) }
			}.onFailure { exception ->
				Log.e(TAG, "Failed to uninstall plugin: $pluginId", exception)
			}
		}

	override suspend fun getPluginMetadataFromFile(pluginFile: File): Result<PluginMetadata> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				manager.getPluginMetadataOnly(pluginFile).getOrThrow().toPluginMetadata()
			}
		}

	override suspend fun haveMatchingSignatures(
		incomingFile: File,
		existingPluginId: String,
	): Result<Boolean> =
		withContext(Dispatchers.IO) {
			runCatching {
				pluginManager?.haveMatchingSignatures(incomingFile, existingPluginId)
					?: throw IllegalStateException("Plugin system not available")
			}
		}

	override suspend fun installPluginFromFile(pluginFile: File): Result<Unit> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")

				val validationResult = manager.getPluginValidation(pluginFile)
				if (validationResult.isFailure) {
					pluginFile.delete()
					throw validationResult.exceptionOrNull()
						?: Exception("Failed to read plugin metadata")
				}

				val validation = validationResult.getOrNull()!!
				val metadata = validation.manifest
				val pluginId = metadata.id

				if (validation.isDebug) {
					val missing =
						listOfNotNull(
							"icon_day".takeIf {
								metadata.iconDay == null || !validation.iconDayEntryExists
							},
							"icon_night".takeIf {
								metadata.iconNight == null || !validation.iconNightEntryExists
							},
						).joinToString(" and ") { "\"$it\"" }
					if (missing.isNotEmpty()) {
						pluginFile.delete()
						throw IllegalArgumentException(
							"[$pluginId] Missing $missing for debug plugin. Debug plugins must declare and ship both icon_day and icon_night assets.",
						)
					}
				}

				val fileExtension =
					if (pluginFile.name.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true)) ".$PLUGIN_ARCHIVE_EXTENSION" else ".apk"
				// A name of its own per build: Android caches a plugin's resources, assets and native
				// libraries by path, so the new build would otherwise run against the old one's.
				val finalFileName = "${PluginBuildFiles.fileStem(pluginId, pluginFile)}$fileExtension"

				if (!pluginsDir.exists()) {
					pluginsDir.mkdirs()
				}

				val finalFile = File(pluginsDir, finalFileName)

				// No load may run between the unload and the copy: it could load the old file again.
				manager.whileNotLoading {
					try {
						manager.uninstallPlugin(pluginId).also {
							Log.d(TAG, "Uninstalled existing version of plugin: $pluginId")
						}
					} catch (e: Exception) {
						Log.w(TAG, "Error uninstalling existing plugin: ${e.message}")
					}
					// loadPlugins() keeps a plugin that is still loaded, so the new file would never load.
					if (manager.getPlugin(pluginId) != null) throw PluginStillLoadedException(pluginId)

					try {
						pluginFile.copyTo(finalFile, overwrite = true)
						Log.d(TAG, "Plugin file copied to: ${finalFile.absolutePath}")
						pluginFile.delete()
					} catch (e: Exception) {
						Log.e(TAG, "Failed to copy plugin file to plugins directory", e)
						// A copy cut short can't be read, so nothing finds it by its plugin ID: neither the
						// check below nor a later uninstall. Each build has a name of its own, so this
						// deletes only the failed copy.
						finalFile.delete()
						// With no file of the plugin left, the install error names it. An old build that
						// could not be deleted loads again, so its failure stays.
						if (manager.forgetLoadFailureWithoutFile(pluginId)) forgetLoadFailure(pluginId)
						throw e
					}
				}

				var failedToLoad = false
				var loadError: String? = null
				// The clean-up runs under the load lock: a load in between could list the file before
				// the delete and record its failure again, or clear the error before it is read.
				manager.loadPlugins {
					if (manager.getPlugin(pluginId) == null) {
						failedToLoad = true
						// Read before the failure is forgotten below.
						loadError = manager.getLoadError(pluginId)
						// The new package replaced the previous one but failed to load. Remove the broken
						// artifact so subsequent loadPlugins() calls don't keep retrying it.
						finalFile.delete()
						// With no file of the plugin left, the install error names it. An old build that
						// could not be deleted loads again, so its failure stays.
						if (manager.forgetLoadFailureWithoutFile(pluginId)) forgetLoadFailure(pluginId)
					}
					recordLoadFailures(manager)
				}

				if (failedToLoad) {
					throw IllegalStateException(
						loadError ?: "Plugin \"$pluginId\" was installed but failed to load.",
					)
				}
			}.onFailure { exception ->
				Log.e(TAG, "Failed to install plugin from file: ${pluginFile.absolutePath}", exception)
			}
		}

	override suspend fun reloadPlugins(): Result<Unit> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")

				manager.loadPlugins { recordLoadFailures(manager) }
			}.onFailure { exception ->
				Log.e(TAG, "Failed to reload plugins", exception)
			}
		}

	override suspend fun getOfflineDocs(pluginId: String): Result<PluginOfflineDocs> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				manager.getOfflineDocs(pluginId) ?: throw IllegalStateException("Plugin not loaded: $pluginId")
			}.onFailure { exception ->
				Log.e(TAG, "Failed to read offline docs of plugin: $pluginId", exception)
			}
		}

	override suspend fun prepareReadmePage(pluginId: String): Result<File> =
		prepareOfflineDocsPage(pluginId) { docsDir ->
			val markdown = File(docsDir, PluginOfflineDocs.README_FILE).readText()
			File(docsDir, README_PAGE).apply { writeText(markdownToHtmlPage(markdown)) }
		}

	override suspend fun prepareDocumentationPage(pluginId: String): Result<File> =
		prepareOfflineDocsPage(pluginId) { docsDir ->
			File(docsDir, PluginOfflineDocs.DOCUMENTATION_INDEX_FILE).takeIf { it.isFile }
				?: throw FileNotFoundException(PluginOfflineDocs.DOCUMENTATION_INDEX_FILE)
		}

	private suspend fun prepareOfflineDocsPage(
		pluginId: String,
		page: (docsDir: File) -> File,
	): Result<File> =
		withContext(Dispatchers.IO) {
			runCatching {
				val manager =
					pluginManager
						?: throw IllegalStateException("Plugin system not available")
				val docsDir = manager.extractOfflineDocs(pluginId) ?: throw IllegalStateException("Plugin not loaded: $pluginId")
				page(docsDir)
			}.onFailure { exception ->
				Log.e(TAG, "Failed to open offline docs of plugin: $pluginId", exception)
			}
		}

	override fun isPluginManagerAvailable(): Boolean {
		val available = pluginManager != null
		return available
	}
}

private const val PAGE_STYLE =
	"body{font-family:sans-serif;line-height:1.5;margin:16px;overflow-wrap:break-word}" +
		"pre{overflow-x:auto;padding:8px;background:rgba(128,128,128,.15)}" +
		"img{max-width:100%}"

private fun markdownToHtmlPage(markdown: String): String {
	val body = HtmlRenderer.builder().build().render(Parser.builder().build().parse(markdown))
	return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
		"<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
		"<meta name=\"color-scheme\" content=\"light dark\">" +
		"<style>$PAGE_STYLE</style></head><body>$body</body></html>"
}
