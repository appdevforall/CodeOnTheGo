

package org.appdevforall.codeonthego.plugins.manager.core

import android.app.Activity
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.actions.SidebarSlotManager
import org.appdevforall.codeonthego.plugins.IPlugin
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.PluginInfo
import org.appdevforall.codeonthego.plugins.PluginLogger
import org.appdevforall.codeonthego.plugins.PluginMetadata
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.ServiceRegistry
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.plugins.extensions.BuildActionExtension
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.EditorDecorationProvider
import org.appdevforall.codeonthego.plugins.extensions.FileOpenExtension
import org.appdevforall.codeonthego.plugins.extensions.FileTabMenuItem
import org.appdevforall.codeonthego.plugins.extensions.LanguageDefinition
import org.appdevforall.codeonthego.plugins.extensions.LanguageExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginSettingsEntry
import org.appdevforall.codeonthego.plugins.extensions.SettingsExtension
import org.appdevforall.codeonthego.plugins.extensions.SnippetExtension
import org.appdevforall.codeonthego.plugins.extensions.UIExtension
import org.appdevforall.codeonthego.plugins.manager.build.PluginBuildActionManager
import org.appdevforall.codeonthego.plugins.manager.context.PluginContextImpl
import org.appdevforall.codeonthego.plugins.manager.context.PluginLifecycleDispatcher
import org.appdevforall.codeonthego.plugins.manager.context.PluginLoggerImpl
import org.appdevforall.codeonthego.plugins.manager.context.PluginRegistry
import org.appdevforall.codeonthego.plugins.manager.context.ResourceManagerImpl
import org.appdevforall.codeonthego.plugins.manager.context.ServiceRegistryImpl
import org.appdevforall.codeonthego.plugins.manager.context.SharedServiceRegistry
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginDocumentationManager
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import org.appdevforall.codeonthego.plugins.manager.fragment.PluginFragmentFactory
import org.appdevforall.codeonthego.plugins.manager.language.PluginLanguageContribution
import org.appdevforall.codeonthego.plugins.manager.loaders.PluginLoader
import org.appdevforall.codeonthego.plugins.manager.loaders.PluginManifest
import org.appdevforall.codeonthego.plugins.manager.loaders.PluginResourceContext
import org.appdevforall.codeonthego.plugins.manager.loaders.toPluginMetadata
import org.appdevforall.codeonthego.plugins.manager.project.PluginProjectManager
import org.appdevforall.codeonthego.plugins.manager.security.PluginSecurityManager
import org.appdevforall.codeonthego.plugins.manager.services.CogoProjectProvider
import org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointSource
import org.appdevforall.codeonthego.plugins.manager.services.IdeArchiveServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeCommandServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeEditorServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeEditorTabServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeEnvironmentServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeFeatureFlagServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeFileServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeKeymapServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeLogServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeProjectManipulationServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeProjectServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeSidebarServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeSnippetServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeTemplateServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeTerminalServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeThemeServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeTooltipServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeUIServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.KeymapSource
import org.appdevforall.codeonthego.plugins.manager.services.PluginBuildService
import org.appdevforall.codeonthego.plugins.manager.services.PluginWorkspaceEvents
import org.appdevforall.codeonthego.plugins.manager.services.SqlTemplateServiceImpl
import org.appdevforall.codeonthego.plugins.manager.snippets.PluginSnippetManager
import org.appdevforall.codeonthego.plugins.manager.ui.PluginEditorTabManager
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpointService
import org.appdevforall.codeonthego.plugins.services.IdeArchiveService
import org.appdevforall.codeonthego.plugins.services.IdeBuildService
import org.appdevforall.codeonthego.plugins.services.IdeCommandService
import org.appdevforall.codeonthego.plugins.services.IdeEditorService
import org.appdevforall.codeonthego.plugins.services.IdeEditorTabService
import org.appdevforall.codeonthego.plugins.services.IdeEnvironmentService
import org.appdevforall.codeonthego.plugins.services.IdeFeatureFlagService
import org.appdevforall.codeonthego.plugins.services.IdeFileService
import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.codeonthego.plugins.services.IdeLogService
import org.appdevforall.codeonthego.plugins.services.IdeProjectManipulationService
import org.appdevforall.codeonthego.plugins.services.IdeProjectService
import org.appdevforall.codeonthego.plugins.services.IdeSidebarService
import org.appdevforall.codeonthego.plugins.services.IdeSnippetService
import org.appdevforall.codeonthego.plugins.services.IdeTemplateService
import org.appdevforall.codeonthego.plugins.services.IdeTerminalService
import org.appdevforall.codeonthego.plugins.services.IdeThemeService
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService
import org.appdevforall.codeonthego.plugins.services.IdeUIService
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.appdevforall.codeonthego.projects.IProjectManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class PluginManager private constructor(
	private val context: Context,
	private val eventBus: Any, // EventBus reference to avoid direct dependency
	private val logger: PluginLogger,
) {
	/**
	 * Interface for providing the current Activity context for UI operations
	 */
	fun interface ActivityProvider {
		fun getCurrentActivity(): Activity?
	}

	/**
	 * Interface for validating file/path access for plugins
	 */
	interface PluginPathValidator {
		fun isPathAllowed(path: File): Boolean

		fun getAllowedPaths(): List<String>
	}

	@Volatile
	private var activityProvider: ActivityProvider? = null
	private var pathValidator: PluginPathValidator? = null

	@Volatile
	private var editorProvider: IdeEditorServiceImpl.EditorProvider? = null

	/**
	 * Stable provider handed to every plugin service that needs the current Activity. Resolving
	 * through [activityProvider] on each call means services created before the activity registers
	 * a provider (or after it swaps one in) still see the live value.
	 */
	private val delegatingActivityProvider = ActivityProvider { activityProvider?.getCurrentActivity() }

	/**
	 * Every editor callback registered by a plugin, kept so we can detach them from an outgoing
	 * [editorProvider] and replay them onto an incoming one — otherwise registration made during
	 * the early-boot window (or across an editor activity restart) drops on the floor.
	 *
	 * Guarded by [editorCallbackLock], which serializes registration against provider swaps so a
	 * callback can never be left attached to a replaced provider or attached twice to a new one.
	 */
	private val editorCallbackLock = Any()
	private val fileChangeCallbacks = linkedSetOf<(File?) -> Unit>()
	private val contentChangeCallbacks = linkedSetOf<(String, Int, Int, String) -> Unit>()

	/**
	 * Stable provider handed to every plugin's [IdeEditorServiceImpl]. Each call delegates to
	 * the currently-set [editorProvider] (or returns a no-op default when none is wired). This
	 * lets the editor activity register/unregister a real provider over its lifecycle without
	 * having to rebuild already-loaded plugin services.
	 */
	private val delegatingEditorProvider =
		object : IdeEditorServiceImpl.EditorProvider {
			private fun current(): IdeEditorServiceImpl.EditorProvider? = editorProvider

			override fun getCurrentFile(): File? = current()?.getCurrentFile()

			override fun getOpenFiles(): List<File> = current()?.getOpenFiles() ?: emptyList()

			override fun isFileOpen(file: File): Boolean = current()?.isFileOpen(file) ?: false

			override fun getCurrentSelection(): String? = current()?.getCurrentSelection()

			override fun getCurrentFileContent(): String? = current()?.getCurrentFileContent()

			override fun getFileContent(file: File): String? = current()?.getFileContent(file)

			override fun getCurrentCursorPosition() = current()?.getCurrentCursorPosition()

			override fun getCurrentSelectionRange() = current()?.getCurrentSelectionRange()

			override fun getCurrentLineText(): String? = current()?.getCurrentLineText()

			override fun getLineText(
				file: File,
				lineNumber: Int,
			): String? = current()?.getLineText(file, lineNumber)

			override fun getLineCount(file: File): Int = current()?.getLineCount(file) ?: 0

			override fun getWordAtCursor(): String? = current()?.getWordAtCursor()

			override fun getCurrentLanguageId(): String? = current()?.getCurrentLanguageId()

			override fun getFileLanguageId(file: File): String? = current()?.getFileLanguageId(file)

			override fun isFileModified(file: File): Boolean = current()?.isFileModified(file) ?: false

			override fun getModifiedFiles(): List<File> = current()?.getModifiedFiles() ?: emptyList()

			override fun openFile(file: File): Boolean = current()?.openFile(file) ?: false

			override fun openFileAt(
				file: File,
				line: Int,
				column: Int,
			): Boolean = current()?.openFileAt(file, line, column) ?: false

			override fun saveCurrentFile(): Boolean = current()?.saveCurrentFile() ?: false

			override suspend fun saveFile(file: File): Boolean = current()?.saveFile(file) ?: false

			override fun insertTextAtCursor(text: String): Boolean = current()?.insertTextAtCursor(text) ?: false

			override fun replaceSelection(text: String): Boolean = current()?.replaceSelection(text) ?: false

			override fun appendToLine(
				file: File,
				line: Int,
				text: String,
			): Boolean = current()?.appendToLine(file, line, text) ?: false

			override fun prependToLine(
				file: File,
				line: Int,
				text: String,
			): Boolean = current()?.prependToLine(file, line, text) ?: false

			override fun replaceLine(
				file: File,
				line: Int,
				newText: String,
			): Boolean = current()?.replaceLine(file, line, newText) ?: false

			override fun insertLineBefore(
				file: File,
				line: Int,
				text: String,
			): Boolean = current()?.insertLineBefore(file, line, text) ?: false

			override fun deleteLine(
				file: File,
				line: Int,
			): Boolean = current()?.deleteLine(file, line) ?: false

			override fun replaceRange(
				file: File,
				range: org.appdevforall.codeonthego.plugins.services.SelectionRange,
				newText: String,
			): Boolean = current()?.replaceRange(file, range, newText) ?: false

			override fun showPeerCursor(
				file: File,
				line: Int,
				column: Int,
				peerId: String,
				peerName: String,
				peerColor: Int,
			): Boolean = current()?.showPeerCursor(file, line, column, peerId, peerName, peerColor) ?: false

			override fun hidePeerCursor(
				file: File,
				peerId: String,
			): Boolean = current()?.hidePeerCursor(file, peerId) ?: false

			override fun clearPeerCursors(file: File) {
				current()?.clearPeerCursors(file)
			}

			override fun addFileChangeCallback(callback: (File?) -> Unit) {
				synchronized(editorCallbackLock) {
					if (fileChangeCallbacks.add(callback)) {
						attachFileChangeCallback(editorProvider, callback)
					}
				}
			}

			override fun removeFileChangeCallback(callback: (File?) -> Unit) {
				synchronized(editorCallbackLock) {
					if (fileChangeCallbacks.remove(callback)) {
						detachFileChangeCallback(editorProvider, callback)
					}
				}
			}

			override fun addContentChangeCallback(callback: (String, Int, Int, String) -> Unit) {
				synchronized(editorCallbackLock) {
					if (contentChangeCallbacks.add(callback)) {
						attachContentChangeCallback(editorProvider, callback)
					}
				}
			}

			override fun removeContentChangeCallback(callback: (String, Int, Int, String) -> Unit) {
				synchronized(editorCallbackLock) {
					if (contentChangeCallbacks.remove(callback)) {
						detachContentChangeCallback(editorProvider, callback)
					}
				}
			}

			override fun showInlineSuggestion(
				pluginId: String,
				text: String,
			) {
				current()?.showInlineSuggestion(pluginId, text)
			}

			override fun dismissInlineSuggestion(pluginId: String) {
				current()?.dismissInlineSuggestion(pluginId)
			}
		}

	// Configurable permissions for different services
	private var projectServicePermissions: Set<PluginPermission> = setOf(PluginPermission.FILESYSTEM_READ)

	companion object {
		@Volatile
		@Suppress("ktlint:standard:property-naming")
		private var INSTANCE: PluginManager? = null

		fun getInstance(
			context: Context,
			eventBus: Any,
			logger: PluginLogger,
		): PluginManager =
			INSTANCE ?: synchronized(this) {
				INSTANCE ?: PluginManager(context, eventBus, logger).also { INSTANCE = it }
			}

		/**
		 * Get the already initialized instance, or null if not yet initialized
		 */
		fun getInstance(): PluginManager? = INSTANCE
	}

	private val loadedPlugins = ConcurrentHashMap<String, LoadedPlugin>()
	private val pluginStates = ConcurrentHashMap<String, Boolean>()
	private val loadFailures = ConcurrentHashMap<String, String>()
	private val pluginRegistry = PluginRegistry(context)
	private val securityManager = PluginSecurityManager()
	private val serviceRegistry = SharedServiceRegistry()
	private val lifecycleDispatcher = PluginLifecycleDispatcher()

	private val pluginsDir = File(context.filesDir, "plugins")
	private val buildFiles =
		PluginBuildFiles.inDataDir(pluginsDir, context.dataDir) { file ->
			PluginLoader(context, file).getPluginMetadata()?.id
		}
	private val documentationManager = PluginDocumentationManager(context)
	private var templateReloadListener: (() -> Unit)? = null
	private var snippetRefreshListener: ((String) -> Unit)? = null

	@Volatile
	private var languageContributionsListener: (() -> Unit)? = null
	val crashTracker = PluginCrashTracker(context, logger)

	private val statePersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val statePersistMutex = Mutex()

	// One plugin load at a time. Startup and an install can both load plugins, and two loads that
	// overlap could each find a plugin not loaded yet and load it twice.
	private val loadMutex = Mutex()

	// How long a load, install or uninstall waits for the load lock. Internal so tests can shorten it.
	internal var loadLockWaitMs = 30_000L

	fun setTemplateReloadListener(listener: (() -> Unit)?) {
		this.templateReloadListener = listener
		PluginProjectManager.getInstance().setTemplateReloadListener(listener)
	}

	fun setSnippetRefreshListener(listener: ((String) -> Unit)?) {
		this.snippetRefreshListener = listener
	}

	fun setLanguageContributionsListener(listener: (() -> Unit)?) {
		this.languageContributionsListener = listener
	}

	private fun notifyLanguageContributionsChanged(plugin: IPlugin) {
		if (plugin is LanguageExtension) {
			languageContributionsListener?.invoke()
		}
	}

	// Helper methods for cleaner error handling
	private fun <T> executeWithErrorHandling(
		operationDescription: String,
		pluginId: String? = null,
		operation: () -> T,
	): Result<T> =
		runCatching(operation).onFailure { exception ->
			val contextInfo = if (pluginId != null) " for plugin $pluginId" else ""
			logger.error("Failed to $operationDescription$contextInfo", exception)
		}

	private fun <T> registerServiceWithErrorHandling(
		serviceRegistry: ServiceRegistryImpl,
		serviceClass: Class<T>,
		pluginId: String,
		serviceName: String,
		serviceFactory: () -> T,
	) {
		executeWithErrorHandling("create $serviceName service", pluginId) {
			val serviceInstance = serviceFactory()
			serviceRegistry.register(serviceClass, serviceInstance)
			logger.debug("Registered $serviceName service for plugin: $pluginId")
		}
	}

	// IDE service providers
	private val projectProvider = CogoProjectProvider()

	/**
	 * The root of the project open in the editor, or null on the home screen. Not [projectProvider]:
	 * `GeneralPreferences.lastOpenedProject` still names a project after it is closed, and so does
	 * [IProjectManager.projectDirPath]. The editor activity registers [editorProvider] while it shows
	 * a project and clears it when it ends, so that is what says a project is open.
	 */
	private fun openProjectRoot(): File? {
		if (editorProvider == null) return null
		return IProjectManager
			.getInstance()
			.projectDirPath
			.takeIf { it.isNotEmpty() }
			?.let(::File)
	}

	/** Where [DebuggerEndpointService] reads. Private, so no member of this class hands it out. This does not seal every path: see [DebuggerEndpointServiceImpl]. */
	private val debuggerEndpointSource = AtomicReference<DebuggerEndpointSource?>()

	/**
	 * Installs where every plugin's [DebuggerEndpointService] reads the SQLite debugger endpoints apps
	 * reported. The app installs it before plugins load; when it cannot, plugins load anyway and their
	 * getEndpoints() throws IllegalStateException. Installing the same source again does nothing:
	 * the app's start runs again when a later step of it failed (CredentialProtectedApplicationLoader.load
	 * retries after the user unlocks). Plugins share this class loader, so a different source, which can
	 * only be a plugin's, fails rather than replacing or blanking the source for every plugin.
	 *
	 * @throws IllegalStateException if a different source is already installed
	 */
	fun installDebuggerEndpointSource(source: DebuggerEndpointSource) {
		// Never cleared, so once compareAndSet fails, get() is the installed source.
		check(debuggerEndpointSource.compareAndSet(null, source) || debuggerEndpointSource.get() === source) {
			"A different SQLite debugger endpoint source is already installed"
		}
	}

	/** Where [IdeKeymapService] reads and writes. Private, like [debuggerEndpointSource]. */
	private val keymapSource = AtomicReference<KeymapSource?>()

	/**
	 * Installs where every plugin's [IdeKeymapService] reads and writes the keymap. Same rules as
	 * [installDebuggerEndpointSource]: installing the same source again does nothing, and a different
	 * one fails rather than replace it for every plugin.
	 *
	 * @throws IllegalStateException if a different source is already installed
	 */
	fun installKeymapSource(source: KeymapSource) {
		check(keymapSource.compareAndSet(null, source) || keymapSource.get() === source) {
			"A different keymap source is already installed"
		}
	}

	init {
		if (!pluginsDir.exists()) {
			pluginsDir.mkdirs()
		}
	}

	/** Loads every plugin file not loaded yet. Waits for a load already under way: see [withLoadLock]. */
	suspend fun loadPlugins() = withLoadLock("load plugins") { loadAllPlugins() }

	/**
	 * As [loadPlugins], then runs [afterLoad] still holding the load lock, so another load can't
	 * change [getLoadFailures] while it reads them. Skipped when the load throws. [afterLoad] must not
	 * load or call [whileNotLoading]: the lock is not reentrant, so that would wait out [loadLockWaitMs].
	 */
	suspend fun loadPlugins(afterLoad: suspend () -> Unit) =
		withLoadLock("load plugins") {
			loadAllPlugins()
			afterLoad()
		}

	/**
	 * Runs [block] while no plugin load is under way. Install swaps a plugin's file in it, so a load
	 * that started first can't load the old file after the old version was unloaded. See [withLoadLock].
	 */
	suspend fun <T> whileNotLoading(block: suspend () -> T): T = withLoadLock("change a plugin file", block)

	/**
	 * Runs [block] holding the load lock, waiting at most [loadLockWaitMs] for it, then without it.
	 * A load holds the lock while plugins' initialize() and activate() run, so a plugin that never
	 * returns would otherwise block every later install and uninstall for good, including installing
	 * its fixed version. Going on without the lock is how loads behaved before it existed, with the
	 * same risks, now only behind a plugin stuck past the wait: if that stuck load later finishes,
	 * it can register a second instance of its plugin beside one loaded meanwhile, or, failing,
	 * drop by plugin id the listeners and sidebar slots of the instance installed meanwhile.
	 */
	private suspend fun <T> withLoadLock(
		action: String,
		block: suspend () -> T,
	): T {
		val locked = loadMutex.lockWithin(loadLockWaitMs)
		if (!locked) {
			logger.warn("A plugin load has held the load lock for over ${loadLockWaitMs / 1000} s; going on to $action without it")
		}
		return try {
			block()
		} finally {
			if (locked) loadMutex.unlock()
		}
	}

	private suspend fun loadAllPlugins() =
		withContext(Dispatchers.IO) {
			logger.info("Loading plugins from directory: ${pluginsDir.absolutePath}")

			// Load plugin states first
			loadPluginStates()

			// After loading all plugins, verify documentation for already loaded plugins
			verifyDocumentationForLoadedPlugins()

			val allFiles =
				pluginsDir.listFiles { file ->
					file.isFile && file.name.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true)
				} ?: return@withContext

			// Loading a file again would replace its entry without deactivating the old instance.
			val loadedPaths = loadedPlugins.values.map { it.apkPath }.toSet()
			val pluginFiles = allFiles.filter { it.absolutePath !in loadedPaths }

			logger.info("Found ${allFiles.size} plugin files, ${pluginFiles.size} not loaded yet")

			// Keep what a loaded plugin failed at (activation), which a skipped file cannot report again.
			loadFailures.keys.removeAll { !loadedPlugins.containsKey(it) }

			// Load plugins in parallel
			val loadJobs =
				pluginFiles.map { pluginFile ->
					async {
						logger.debug("Loading plugin: ${pluginFile.name}")
						val result =
							try {
								loadPlugin(pluginFile)
							} catch (e: CancellationException) {
								throw e
							} catch (e: Throwable) {
								Result.failure(e)
							}
						result.onFailure { error -> recordLoadFailure(pluginFile, error) }
					}
				}

			// Wait for all plugins to load
			loadJobs.awaitAll()

			logger.info("Successfully loaded ${loadedPlugins.size} plugins")

			// Verify documentation after all plugins are loaded
			verifyDocumentationForLoadedPlugins()
		}

	/**
	 * Verify and recreate documentation for all loaded plugins that support it.
	 * This ensures documentation is present even after database updates.
	 */
	private suspend fun verifyDocumentationForLoadedPlugins() =
		withContext(Dispatchers.IO) {
			val pluginsWithDocs =
				loadedPlugins.values
					.filter { it.plugin is DocumentationExtension }
					.associate { it.manifest.id to it.plugin as DocumentationExtension }

			if (pluginsWithDocs.isNotEmpty()) {
				logger.info("Verifying documentation for ${pluginsWithDocs.size} plugins")
				val recreatedCount = documentationManager.verifyAllPluginDocumentation(pluginsWithDocs)
				if (recreatedCount > 0) {
					logger.info("Recreated missing documentation for $recreatedCount plugins")
				}
			}
		}

	/**
	 * Public method to manually trigger documentation verification.
	 * Can be called when database changes are detected.
	 */
	suspend fun verifyAllPluginDocumentation() =
		withContext(Dispatchers.IO) {
			verifyDocumentationForLoadedPlugins()
		}

	private fun loadAndValidate(pluginFile: File): Result<Pair<PluginManifest, PluginLoader>> {
		if (!pluginFile.exists()) return Result.failure(IllegalArgumentException("Plugin file does not exist: ${pluginFile.absolutePath}"))
		if (!pluginFile.canRead()) return Result.failure(IllegalArgumentException("Cannot read plugin file: ${pluginFile.absolutePath}"))
		val loader = PluginLoader(context, pluginFile)
		val manifest =
			loader.getPluginMetadata()
				?: return Result.failure(IllegalArgumentException("Plugin manifest not found in: ${pluginFile.name}"))
		return Result.success(manifest to loader)
	}

	/**
	 * The manifest, its ID unchecked: the Add-ons Manager reports this failing as an unreadable file,
	 * so a bad ID is left for [getPluginValidation] to report. Don't build a path from it.
	 */
	fun getPluginMetadataOnly(pluginFile: File): Result<PluginManifest> = loadAndValidate(pluginFile).map { it.first }

	/** Fails for a plugin ID that is a path: install deletes and creates folders named after it. */
	fun getPluginValidation(pluginFile: File): Result<PluginValidation> {
		val (manifest, loader) = loadAndValidate(pluginFile).getOrElse { return Result.failure(it) }
		checkPluginId(manifest.id).onFailure { return Result.failure(it) }
		return Result.success(
			PluginValidation(
				manifest = manifest,
				isDebug = loader.isDebuggable(),
				iconDayEntryExists = manifest.iconDay?.let(loader::hasEntry) ?: false,
				iconNightEntryExists = manifest.iconNight?.let(loader::hasEntry) ?: false,
			),
		)
	}

	/**
	 * Load plugin and return both the plugin instance and its metadata
	 */
	fun loadPluginWithMetadata(pluginFile: File): Result<Pair<IPlugin, PluginManifest>> {
		logger.info("Attempting to load plugin with metadata: ${pluginFile.name}")

		// Pre-flight checks
		if (!pluginFile.exists()) {
			val error = "Plugin file does not exist: ${pluginFile.absolutePath}"
			logger.error(error)
			return Result.failure(IllegalArgumentException(error))
		}

		if (!pluginFile.canRead()) {
			val error = "Cannot read plugin file: ${pluginFile.absolutePath}"
			logger.error(error)
			return Result.failure(IllegalArgumentException(error))
		}

		if (!pluginFile.name.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true)) {
			val error = "Only CGP plugins are supported. File: ${pluginFile.name}"
			logger.error(error)
			return Result.failure(IllegalArgumentException(error))
		}

		// Create plugin loader
		val pluginLoader = PluginLoader(context, pluginFile)

		// Get plugin manifest from
		val manifest = pluginLoader.getPluginMetadata()
		if (manifest == null) {
			return Result.failure(IllegalArgumentException("Plugin manifest not found in CGP: ${pluginFile.name}"))
		}

		// Load the plugin
		val pluginResult = loadPlugin(pluginFile)
		return if (pluginResult.isSuccess) {
			val plugin = pluginResult.getOrNull()!!
			Result.success(plugin to manifest)
		} else {
			Result.failure(pluginResult.exceptionOrNull() ?: RuntimeException("Failed to load plugin"))
		}
	}

	/**
	 * Load plugin with full resource support
	 */
	fun loadPlugin(file: File): Result<IPlugin> {
		var reservedSlotsPluginId: String? = null
		// The new plugin's context until loadedPlugins holds the plugin. Every way out before that, a
		// failure path or a throw, leaves a plugin whose initialize() may have started threads, so the
		// finally below closes its endpoint service. Once loaded, disabling or unloading closes it.
		var notLoadedContext: PluginContext? = null
		// Set once initialize() may have registered workspace listeners, so a later failure drops them.
		var listenersPluginId: String? = null
		return try {
			logger.debug("Loading plugin from: ${file.absolutePath}")

			// Validate prerequisites
			if (!file.exists() || !file.canRead()) {
				return Result.failure(IllegalArgumentException("Plugin  does not exist or is not readable: ${file.absolutePath}"))
			}

			// Create plugin loader
			val pluginLoader = PluginLoader(context, file)

			// Validate signature
			if (!pluginLoader.validateSignature()) {
				logger.warn("signature validation failed for: ${file.name}")
				// Continue anyway for development
			}

			// Get plugin manifest from
			val manifest = pluginLoader.getPluginMetadata()
			if (manifest == null) {
				return Result.failure(IllegalArgumentException("Plugin manifest not found in: ${file.name}"))
			}
			checkPluginId(manifest.id).onFailure { return Result.failure(it) }

			logger.debug("Parsed manifest for plugin: ${manifest.name} (${manifest.id})")

			// loadPlugins() runs on every install. Loading a plugin that is already loaded again would
			// leave the old instance active, its listeners still registered, beside the new one.
			// Installing over a plugin unloads it first, so its new file still loads.
			loadedPlugins[manifest.id]?.let { loaded ->
				logger.debug("Plugin already loaded, keeping its instance: ${manifest.id}")
				return Result.success(loaded.plugin)
			}

			if (!securityManager.validatePlugin(file, manifest)) {
				return Result.failure(SecurityException("plugin failed security validation: ${manifest.id}"))
			}

			if (manifest.sidebarItems > 0) {
				SidebarSlotManager.reservePluginSlots(manifest.id, manifest.sidebarItems)
				reservedSlotsPluginId = manifest.id
			}

			// Parse permissions
			val permissions =
				executeWithErrorHandling("parse permissions", manifest.id) {
					manifest.permissions
						.mapNotNull { permissionStr ->
							PluginPermission.values().find { it.key == permissionStr } ?: run {
								logger.warn("Invalid permission in plugin manifest: $permissionStr")
								null
							}
						}.toSet()
				}.getOrElse { emptySet() }

			var nativeLibPath: String? =
				try {
					buildFiles.extractNativeLibs(manifest.id, file, Build.SUPPORTED_ABIS[0])?.absolutePath
				} catch (e: Exception) {
					logger.warn("Failed to extract native libs for plugin: ${manifest.id}", e)
					null
				}

			val (iconDayPath, iconNightPath) =
				try {
					pluginLoader.extractPluginIcons(manifest.id, manifest)
				} catch (e: Exception) {
					logger.warn("Failed to extract icons for plugin: ${manifest.id}", e)
					null to null
				}

			if (nativeLibPath != null && !permissions.contains(PluginPermission.NATIVE_CODE)) {
				File(nativeLibPath).deleteWithoutFollowingLinks()
				if (manifest.sidebarItems > 0) {
					SidebarSlotManager.releasePluginSlots(manifest.id)
				}
				return Result.failure(
					SecurityException(
						"Plugin '${manifest.name}' bundles native libraries but does not declare " +
							"'native.code' permission. Add 'native.code' to plugin.permissions in the manifest.",
					),
				)
			}

			val classLoader = pluginLoader.loadPluginClasses(this::class.java.classLoader!!, nativeLibPath)

			logger.debug("Loading main class: ${manifest.mainClass}")
			val pluginClass =
				executeWithErrorHandling("load main class ${manifest.mainClass}", manifest.id) {
					classLoader.loadClass(manifest.mainClass)
				}.getOrElse {
					if (manifest.sidebarItems > 0) {
						SidebarSlotManager.releasePluginSlots(manifest.id)
					}
					return Result.failure(it)
				}

			logger.debug("Creating plugin instance for: ${manifest.id}")
			val plugin =
				executeWithErrorHandling("create plugin instance", manifest.id) {
					pluginClass.getDeclaredConstructor().newInstance() as IPlugin
				}.getOrElse {
					if (manifest.sidebarItems > 0) {
						SidebarSlotManager.releasePluginSlots(manifest.id)
					}
					return Result.failure(it)
				}

			// Create plugin context with  resources
			val ctx = pluginLoader.createPluginContext(manifest.id)
			if (ctx == null) {
				if (manifest.sidebarItems > 0) {
					SidebarSlotManager.releasePluginSlots(manifest.id)
				}
				return Result.failure(RuntimeException("Failed to create plugin context for: ${manifest.id}"))
			}

			val pluginContext = createPluginContextWithResources(manifest.id, manifest.name, classLoader, permissions, ctx)
			notLoadedContext = pluginContext

			logger.debug("Initializing  plugin: ${manifest.id}")
			listenersPluginId = manifest.id
			val initResult =
				initializePlugin(plugin, pluginContext).getOrElse { e ->
					logger.error("Plugin initialization threw exception for: ${manifest.id}", e)
					PluginWorkspaceEvents.getInstance().removeAll(manifest.id)
					if (manifest.sidebarItems > 0) {
						SidebarSlotManager.releasePluginSlots(manifest.id)
					}
					return Result.failure(e)
				}

			if (!initResult) {
				logger.warn(" plugin initialization returned false for: ${manifest.id}")
				PluginWorkspaceEvents.getInstance().removeAll(manifest.id)
				if (manifest.sidebarItems > 0) {
					SidebarSlotManager.releasePluginSlots(manifest.id)
				}
				return Result.failure(RuntimeException(" plugin initialization failed for: ${manifest.id}"))
			}

			val isLegacy = (ctx as? PluginResourceContext)?.let { !it.usesCustomPackageId() } ?: true
			PluginFragmentHelper.registerPluginContext(manifest.id, ctx, isLegacy)
			logger.debug("Registered resource context for plugin: ${manifest.id} (legacy=$isLegacy)")
			PluginFragmentHelper.registerServiceRegistry(manifest.id, pluginContext.services)
			logger.debug("Registered service registry for plugin: ${manifest.id}")

			val isEnabled = getPluginState(manifest.id)
			val loadedPlugin =
				LoadedPlugin(
					plugin,
					manifest,
					classLoader,
					pluginContext,
					file.absolutePath,
					isEnabled,
					iconDayPath = iconDayPath,
					iconNightPath = iconNightPath,
					nativeLibraryDir = nativeLibPath?.let(::File),
				)
			loadedPlugins[manifest.id] = loadedPlugin
			notLoadedContext = null

			if (!isEnabled) {
				// A disabled plugin hears no workspace events, as after disablePlugin().
				PluginWorkspaceEvents.getInstance().removeAll(manifest.id)
				logger.info("Successfully loaded  plugin (disabled): ${manifest.name} (${manifest.id})")
				return Result.success(plugin)
			}

			activateLoadedPlugin(loadedPlugin)
			Result.success(plugin)
		} catch (e: Throwable) {
			reservedSlotsPluginId?.let { pluginId ->
				SidebarSlotManager.releasePluginSlots(pluginId)
			}
			listenersPluginId?.let { pluginId ->
				runCatching { PluginWorkspaceEvents.getInstance().removeAll(pluginId) }
			}
			logger.error("Failed to load plugin from ${file.name}: ${e.javaClass.simpleName}: ${e.message}", e)
			val prefix = if (e is RuntimeException) "" else "[${e.javaClass.simpleName}] "
			Result.failure(RuntimeException("Error loading plugin: $prefix${e.message}", e))
		} finally {
			notLoadedContext?.debuggerEndpointService()?.close()
			notLoadedContext?.sqlTemplateService()?.close()
		}
	}

	private fun activateLoadedPlugin(loadedPlugin: LoadedPlugin) {
		val plugin = loadedPlugin.plugin
		val manifest = loadedPlugin.manifest
		runCatching {
			if (plugin is SnippetExtension) {
				PluginSnippetManager.getInstance().registerPlugin(manifest.id, plugin)
			}

			plugin.activate()
			logger.info("Successfully loaded and activated  plugin: ${manifest.name} (${manifest.id})")

			if (plugin is DocumentationExtension) {
				installPluginDocumentationAsync(manifest.id, plugin, loadedPlugin.apkPath)
			}

			val buildActionManager = PluginBuildActionManager.getInstance()
			if (plugin is BuildActionExtension) {
				buildActionManager.registerPlugin(manifest.id, manifest.name, plugin)
				logger.info("Registered build actions for plugin: ${manifest.id}")
			}
			buildActionManager.registerManifestActions(manifest.id, manifest.name, manifest)
			lifecycleDispatcher.notifyActivated(manifest.id)
			notifyLanguageContributionsChanged(plugin)
			loadFailures.remove(manifest.id)
		}.onFailure { e ->
			logger.error("Failed to activate  plugin: ${manifest.id}", e)
			loadFailures[manifest.id] = addonFailureReason(e)
			markDisabled(loadedPlugin)
			savePluginState(manifest.id, false)
			// activate() may have registered workspace listeners before it failed.
			PluginWorkspaceEvents.getInstance().removeAll(manifest.id)
		}
	}

	private fun installPluginDocumentationAsync(
		pluginId: String,
		plugin: DocumentationExtension,
		apkPath: String,
	) {
		CoroutineScope(Dispatchers.IO).launch {
			runDocStep("documentation", pluginId) {
				documentationManager.verifyAndRecreateDocumentation(pluginId, plugin)
			}
			runDocStep("Tier 3 docs", pluginId) {
				documentationManager.verifyAndRecreateTier3Documentation(pluginId, plugin, apkPath)
			}
		}
	}

	private suspend fun runDocStep(
		label: String,
		pluginId: String,
		block: suspend () -> Boolean,
	) {
		runCatching { block() }
			.onSuccess { result ->
				if (result) {
					logger.info("$label verified/installed for plugin: $pluginId")
				} else {
					logger.warn("Failed to verify/install $label for plugin: $pluginId")
				}
			}.onFailure { e ->
				logger.error("Error verifying/installing $label for plugin: $pluginId", e)
			}
	}

	fun unloadPlugin(pluginId: String): Boolean {
		val loadedPlugin = loadedPlugins.remove(pluginId) ?: return false

		// First and on its own: the plugin is already out of loadedPlugins, so if a later cleanup step
		// throws, nothing could drop its listeners afterwards, and none may reach it while it tears down.
		runCatching { PluginWorkspaceEvents.getInstance().removeAll(pluginId) }
			.onFailure { logger.error("Failed to drop workspace listeners for: $pluginId", it) }

		try {
			// First: a later step can throw and end the unload.
			loadedPlugin.context.debuggerEndpointService()?.close()
			loadedPlugin.context.sqlTemplateService()?.close()

			// Remove documentation if plugin implements DocumentationExtension
			if (loadedPlugin.plugin is DocumentationExtension) {
				CoroutineScope(Dispatchers.IO).launch {
					try {
						val docResult = documentationManager.removePluginDocumentation(pluginId, loadedPlugin.plugin)
						if (docResult) {
							logger.info("Removed documentation for plugin: $pluginId")
						} else {
							logger.warn("Failed to remove documentation for plugin: $pluginId")
						}
					} catch (e: Throwable) {
						logger.error("Error removing documentation for plugin: $pluginId", e)
					}

					try {
						val tier3Result = documentationManager.removePluginTier3Documentation(pluginId)
						if (tier3Result) {
							logger.info("Removed Tier 3 docs for plugin: $pluginId")
						} else {
							logger.warn("Failed to remove Tier 3 docs for plugin: $pluginId")
						}
					} catch (e: Exception) {
						logger.error("Error removing Tier 3 docs for plugin: $pluginId", e)
					}
				}
			}

			PluginProjectManager.getInstance().cleanupPluginTemplates(pluginId, loadedPlugins.keys - pluginId)
			PluginSnippetManager.getInstance().cleanupPlugin(pluginId)
			snippetRefreshListener?.invoke(pluginId)

			PluginBuildActionManager.getInstance().cleanupPlugin(pluginId)
			val commandService = loadedPlugin.context.services.get(IdeCommandService::class.java)
			if (commandService is IdeCommandServiceImpl) {
				commandService.cancelAllCommands()
			}
			val terminalService = loadedPlugin.context.services.get(IdeTerminalService::class.java)
			if (terminalService is IdeTerminalServiceImpl) {
				terminalService.cancelAll()
			}

			val templateService = loadedPlugin.context.services.get(IdeTemplateService::class.java)
			if (templateService is IdeTemplateServiceImpl) {
				templateService.cleanupAllTemplates()
			}

			runCatching { loadedPlugin.plugin.deactivate() }.onFailure { e ->
				logger.error("Plugin deactivate threw during unload: $pluginId", e)
			}
			runCatching { loadedPlugin.plugin.dispose() }.onFailure { e ->
				logger.error("Plugin dispose threw during unload: $pluginId", e)
			}

			val themeService = loadedPlugin.context.services.get(IdeThemeService::class.java)
			if (themeService is IdeThemeServiceImpl) {
				themeService.dispose()
			}

			val editorService = loadedPlugin.context.services.get(IdeEditorService::class.java)
			if (editorService is IdeEditorServiceImpl) {
				editorService.dispose()
			}

			// Unregister the plugin's resource context
			PluginFragmentHelper.unregisterPluginContext(pluginId)

			PluginFragmentFactory.unregisterAllClassLoadersForPlugin(pluginId)

			// Drop lifecycle listeners this plugin registered; its classloader is going away.
			lifecycleDispatcher.removeAllFrom(pluginId)

			notifyLanguageContributionsChanged(loadedPlugin.plugin)
			logger.info("Unloaded plugin: $pluginId")
			return true
		} catch (e: Exception) {
			logger.error("Failed to unload plugin: $pluginId", e)
			return false
		}
	}

	/**
	 * Forgets why [pluginId] failed to load once no file of it is left. No load reports it again,
	 * and a record of the failures taken later would name a plugin that is gone. While a file is
	 * left, the next load loads it again, so the failure stays. True when no file is left.
	 *
	 * Call it holding the load lock ([whileNotLoading] or the after-load step of [loadPlugins]):
	 * a load between the file check and the removal could record a failure this then drops.
	 */
	fun forgetLoadFailureWithoutFile(pluginId: String): Boolean {
		if (buildFiles.filesOf(pluginId).isNotEmpty()) return false
		loadFailures.remove(pluginId)
		return true
	}

	fun haveMatchingSignatures(
		incomingFile: File,
		existingPluginId: String,
	): Boolean {
		val existingFile =
			loadedPlugins[existingPluginId]?.apkPath?.let(::File)?.takeIf(File::isFile)
				?: buildFiles.filesOf(existingPluginId).firstOrNull()
		if (existingFile == null) {
			logger.warn("No installed file found for $existingPluginId; treating as mismatch")
			return false
		}
		val incomingSig = readSignature(PluginLoader(context, incomingFile).getSignatureHash(), incomingFile)
		val existingSig = readSignature(PluginLoader(context, existingFile).getSignatureHash(), existingFile)
		val comparison = compareSignatures(incomingSig, existingSig)
		when (comparison) {
			SignatureComparison.SAME -> Unit
			SignatureComparison.BOTH_UNSIGNED -> logger.info("Both files of $existingPluginId are unsigned; allowing the replacement")
			SignatureComparison.ONE_UNSIGNED -> logger.warn("Only one file of $existingPluginId is signed; treating as mismatch")
			SignatureComparison.DIFFERENT -> logger.warn("Signatures of $existingPluginId differ; treating as mismatch")
			SignatureComparison.UNREADABLE -> logger.warn("A signature of $existingPluginId could not be read; treating as mismatch")
		}
		return comparison.allowsReplace
	}

	/**
	 * Removes every installed file of [pluginId] and its state. [keepData] keeps the plugin's own data folder
	 * (PluginContext.getPluginFilesDir), for a caller that installs another build of the same plugin next.
	 */
	fun uninstallPlugin(
		pluginId: String,
		keepData: Boolean = false,
	): Boolean {
		logger.info("=== Starting uninstall for plugin: $pluginId ===")

		// Release sidebar slots reserved by this plugin
		SidebarSlotManager.releasePluginSlots(pluginId)

		// Clean up sidebar actions BEFORE unloading the plugin
		cleanupSidebarActions(pluginId)

		// Then unload the plugin from memory
		val unloaded = unloadPlugin(pluginId)
		if (!unloaded) {
			logger.warn("Could not unload plugin from memory: $pluginId (may already be unloaded)")
		} else {
			logger.info("Successfully unloaded plugin from memory: $pluginId")
		}

		val deleted = buildFiles.delete(pluginId)
		forgetLoadFailureWithoutFile(pluginId)

		// Remove plugin state and cleanup contributions
		if (deleted) {
			if (!unloaded) cleanupContributionsOfUnloadedPlugin(pluginId)
			removePluginState(pluginId)
			crashTracker.removeCrashCount(pluginId)
			cleanupPluginCacheFiles(pluginId, keepData)
			lifecycleDispatcher.notifyUninstalled(pluginId)
			logger.info("Plugin uninstall completed successfully: $pluginId")
		} else {
			logger.error("Failed to uninstall plugin: $pluginId - file not found or could not be deleted")
		}
		logger.info("Uninstall process ended for plugin: $pluginId (success: $deleted) ===")
		return deleted
	}

	/**
	 * Removes what a plugin that is not loaded left on disk: its templates and its documentation.
	 * [unloadPlugin] does this for a loaded plugin; the bundle sync uninstalls dropped plugins at
	 * start-up, before any plugin loads. Snippets and build actions live in memory only.
	 */
	private fun cleanupContributionsOfUnloadedPlugin(pluginId: String) {
		// Nothing may be loaded yet, so every installed plugin's ID guards the template name prefix.
		runCatching {
			PluginProjectManager.getInstance().cleanupPluginTemplates(
				pluginId,
				buildFiles.installedIds() + loadedPlugins.keys - pluginId,
			)
		}.onFailure { logger.error("Failed to clean project templates for: $pluginId", it) }
		CoroutineScope(Dispatchers.IO).launch {
			runCatching { documentationManager.removePluginDocumentation(pluginId) }
				.onFailure { logger.error("Error removing documentation for plugin: $pluginId", it) }
			runCatching { documentationManager.removePluginTier3Documentation(pluginId) }
				.onFailure { logger.error("Error removing Tier 3 docs for plugin: $pluginId", it) }
		}
	}

	fun getPlugin(pluginId: String): IPlugin? = loadedPlugins[pluginId]?.plugin

	/** Why [pluginId] failed to load, in the in-app language. */
	fun getLoadError(pluginId: String): String? = loadFailures[pluginId]?.let { context.inAppLanguage().addonFailureText(it) }

	/**
	 * Every plugin that failed to load or activate, by plugin ID (or file name, when its manifest can't be
	 * read). Each reason is in [addonFailureReason]'s stored form: show it with [addonFailureText].
	 */
	fun getLoadFailures(): Map<String, String> = HashMap(loadFailures)

	private fun recordLoadFailure(
		pluginFile: File,
		error: Throwable,
	) {
		logger.error("Failed to load plugin from ${pluginFile.name}", error)
		val id = loadAndValidate(pluginFile).getOrNull()?.first?.id ?: pluginFile.nameWithoutExtension
		loadFailures[id] = addonFailureReason(error)
	}

	fun getAllPlugins(): List<PluginInfo> =
		loadedPlugins.values.map { loadedPlugin ->
			PluginInfo(
				metadata = loadedPlugin.toPluginMetadata(),
				isEnabled = loadedPlugin.isEnabled,
				isLoaded = true,
			)
		}

	/** The offline docs the loaded plugin [pluginId] carries, or null when no such plugin is loaded. */
	fun getOfflineDocs(pluginId: String): PluginOfflineDocs? = loadedPlugins[pluginId]?.let { PluginOfflineDocs.read(File(it.apkPath)) }

	/** Extracts the loaded plugin [pluginId]'s offline docs into a cache directory and returns it, or null when no such plugin is loaded. */
	fun extractOfflineDocs(pluginId: String): File? {
		val plugin = loadedPlugins[pluginId] ?: return null
		val dir = File(File(context.cacheDir, "plugin_docs"), pluginId)
		PluginOfflineDocs.extract(File(plugin.apkPath), dir)
		return dir
	}

	/**
	 * Get all enabled plugin instances for UI integration
	 */
	fun getAllPluginInstances(): List<IPlugin> =
		loadedPlugins.values
			.filter { it.isEnabled }
			.map { it.plugin }

	fun getLoadedPlugin(pluginId: String): LoadedPlugin? = loadedPlugins[pluginId]?.takeIf { it.isEnabled }

	/**
	 * Get all enabled plugins that implement UI extensions
	 */
	fun getEnabledUIExtensions(): List<org.appdevforall.codeonthego.plugins.extensions.UIExtension> =
		loadedPlugins.values
			.filter { it.isEnabled }
			.map { it.plugin }
			.filterIsInstance<org.appdevforall.codeonthego.plugins.extensions.UIExtension>()

	fun getEnabledFileOpenExtensions(): List<FileOpenExtension> =
		loadedPlugins.values
			.filter { it.isEnabled }
			.map { it.plugin }
			.filterIsInstance<FileOpenExtension>()

	/**
	 * Get all enabled plugins that contribute rows to the IDE Preferences screen.
	 */
	fun getEnabledSettingsExtensions(): List<SettingsExtension> =
		loadedPlugins.values
			.filter { it.isEnabled }
			.map { it.plugin }
			.filterIsInstance<SettingsExtension>()

	/**
	 * The IDE Preferences rows contributed by enabled plugins, each paired with its owning plugin
	 * id. Sorted by [PluginSettingsEntry.order] then title; invisible entries are dropped and a
	 * plugin that throws is skipped rather than taking down the Preferences screen.
	 */
	fun getPluginSettingsEntries(): List<Pair<String, PluginSettingsEntry>> {
		val extensions =
			loadedPlugins.entries
				.filter { it.value.isEnabled }
				.mapNotNull { (pluginId, loaded) ->
					(loaded.plugin as? SettingsExtension)?.let { pluginId to it }
				}

		return collectPluginSettingsEntries(extensions) { pluginId, error ->
			logger.error("Failed to get settings entries for plugin $pluginId", error)
		}
	}

	/**
	 * Get all enabled plugins that provide editor decorations (additive coloring of editor text).
	 */
	fun getEnabledEditorDecorationProviders(): List<EditorDecorationProvider> =
		loadedPlugins.values
			.filter { it.isEnabled }
			.map { it.plugin }
			.filterIsInstance<EditorDecorationProvider>()

	fun getEnabledLanguageContributions(): List<PluginLanguageContribution> =
		loadedPlugins.entries
			.filter { it.value.isEnabled && it.value.plugin is LanguageExtension }
			.flatMap { (pluginId, loaded) ->
				val definitions =
					executeWithErrorHandling("get language definitions", pluginId) {
						(loaded.plugin as LanguageExtension).getLanguages()
					}.getOrDefault(emptyList())
				val assets = PluginFragmentHelper.getPluginContext(pluginId)?.assets
				if (assets == null) {
					logger.error("No resource context registered for plugin $pluginId; ignoring its languages")
					return@flatMap emptyList()
				}
				val nativeLibraryDir = loaded.nativeLibraryDir?.takeIf { it.isDirectory }
				definitions
					.filter { definition -> isLanguageAllowed(pluginId, loaded.manifest, definition, nativeLibraryDir) }
					.map { definition -> PluginLanguageContribution(pluginId, definition, assets, nativeLibraryDir) }
			}

	private fun isLanguageAllowed(
		pluginId: String,
		manifest: PluginManifest,
		definition: LanguageDefinition,
		nativeLibraryDir: File?,
	): Boolean {
		if (definition.server?.command?.isEmpty() == true) {
			logger.error("Plugin $pluginId declares a language server for '${definition.languageId}' with no command")
			return false
		}
		if (definition.server != null && PluginPermission.SYSTEM_COMMANDS.key !in manifest.permissions) {
			logger.error(
				"Plugin $pluginId declares a language server for '${definition.languageId}' without the " +
					"'${PluginPermission.SYSTEM_COMMANDS.key}' permission",
			)
			return false
		}
		val invalidVariable =
			definition.server?.environment?.entries?.firstOrNull { (name, value) ->
				name.isEmpty() || '=' in name || '\u0000' in name || '\u0000' in value
			}
		if (invalidVariable != null) {
			logger.error(
				"Plugin $pluginId declares an invalid environment variable '${invalidVariable.key}' for the " +
					"'${definition.languageId}' language server",
			)
			return false
		}
		if (definition.grammar != null && nativeLibraryDir == null) {
			logger.error("Plugin $pluginId declares a grammar for '${definition.languageId}' but bundles no native libraries")
			return false
		}
		return true
	}

	fun notifyFileOpened(file: File) {
		getEnabledFileOpenExtensions().forEach { extension ->
			executeWithErrorHandling("notify file opened") {
				extension.onFileOpened(file)
			}
		}
	}

	fun notifyFileClosed(file: File) {
		getEnabledFileOpenExtensions().forEach { extension ->
			executeWithErrorHandling("notify file closed") {
				extension.onFileClosed(file)
			}
		}
	}

	fun getFileTabMenuItems(file: File): List<FileTabMenuItem> =
		getEnabledFileOpenExtensions()
			.flatMap { extension ->
				executeWithErrorHandling("get file tab menu items") {
					extension.getFileTabMenuItems(file)
				}.getOrDefault(emptyList())
			}.sortedBy { it.order }

	fun delegateFileOpen(file: File): Boolean {
		val handler =
			getEnabledFileOpenExtensions().firstOrNull { extension ->
				executeWithErrorHandling("check canHandleFileOpen") {
					extension.canHandleFileOpen(file)
				}.getOrDefault(false)
			} ?: return false
		return executeWithErrorHandling("handle file open") {
			handler.handleFileOpen(file)
		}.getOrDefault(false)
	}

	fun getPluginIdForInstance(plugin: IPlugin): String? =
		loadedPlugins.entries
			.find { it.value.plugin === plugin }
			?.key

	fun getClassLoaderForPlugin(plugin: IPlugin): ClassLoader? =
		loadedPlugins.values
			.find { it.plugin === plugin }
			?.classLoader

	fun getClassLoaderForPluginId(pluginId: String): ClassLoader? = loadedPlugins[pluginId]?.classLoader

	fun enablePlugin(pluginId: String): Boolean {
		val loadedPlugin = loadedPlugins[pluginId] ?: return false

		if (loadedPlugin.isEnabled) {
			logger.info("Plugin $pluginId is already enabled")
			return true
		}

		// The services outlive a disable, which closed the terminal and SQLite debugger endpoint services.
		(loadedPlugin.context.services.get(IdeTerminalService::class.java) as? IdeTerminalServiceImpl)?.reopen()
		loadedPlugin.context.debuggerEndpointService()?.reopen()
		loadedPlugin.context.sqlTemplateService()?.reopen()
		// An unload that ran since the lookup above already closed these services; close them again.
		// Enable, disable and unload are still not serialized with each other (out of scope here).
		if (loadedPlugins[pluginId] !== loadedPlugin) {
			loadedPlugin.context.debuggerEndpointService()?.close()
			loadedPlugin.context.sqlTemplateService()?.close()
			(loadedPlugin.context.services.get(IdeTerminalService::class.java) as? IdeTerminalServiceImpl)?.cancelAll()
			logger.warn("Plugin $pluginId was unloaded while it was being enabled; not activating it")
			return false
		}
		loadedPlugin.isEnabled = true
		activateLoadedPlugin(loadedPlugin)
		return if (loadedPlugin.isEnabled) {
			savePluginState(pluginId, true)
			crashTracker.resetCrashCount(pluginId)
			logger.info("Enabled plugin: $pluginId")
			true
		} else {
			logger.error("Failed to enable plugin: $pluginId (activation failed)")
			false
		}
	}

	fun disablePlugin(pluginId: String): Boolean {
		val loadedPlugin = loadedPlugins[pluginId] ?: return false

		if (!loadedPlugin.isEnabled) {
			logger.info("Plugin $pluginId is already disabled")
			return true
		}

		return try {
			cleanupPluginContributions(loadedPlugin)
			loadedPlugin.plugin.deactivate()
			markDisabled(loadedPlugin)
			savePluginState(pluginId, false)
			lifecycleDispatcher.notifyDeactivated(pluginId)
			notifyLanguageContributionsChanged(loadedPlugin.plugin)

			logger.info("Disabled plugin: $pluginId")
			true
		} catch (e: Exception) {
			logger.error("Failed to disable plugin: $pluginId", e)
			false
		}
	}

	fun forceDisablePlugin(pluginId: String) {
		val loadedPlugin = loadedPlugins[pluginId] ?: return
		cleanupSidebarActions(pluginId)
		runCatching { PluginEditorTabManager.getInstance().removePluginTabs(pluginId) }.onFailure { e ->
			logger.error("Failed to remove plugin tabs during force-disable: $pluginId", e)
		}
		cleanupPluginContributions(loadedPlugin)
		runCatching { loadedPlugin.plugin.deactivate() }.onFailure { e ->
			logger.error("Plugin deactivate threw during force-disable: $pluginId", e)
		}
		markDisabled(loadedPlugin)
		savePluginState(pluginId, false)
		lifecycleDispatcher.notifyDeactivated(pluginId)
		notifyLanguageContributionsChanged(loadedPlugin.plugin)
		logger.warn("Force-disabled plugin due to crashes: $pluginId")
	}

	private fun cleanupPluginContributions(loadedPlugin: LoadedPlugin) {
		val pluginId = loadedPlugin.manifest.id
		runCatching { PluginProjectManager.getInstance().cleanupPluginTemplates(pluginId, loadedPlugins.keys - pluginId) }
			.onFailure { logger.error("Failed to clean project templates for: $pluginId", it) }
		runCatching {
			PluginSnippetManager.getInstance().cleanupPlugin(pluginId)
			snippetRefreshListener?.invoke(pluginId)
		}.onFailure { logger.error("Failed to clean snippets for: $pluginId", it) }
		runCatching { PluginBuildActionManager.getInstance().cleanupPlugin(pluginId) }
			.onFailure { logger.error("Failed to clean build actions for: $pluginId", it) }
		// A disabled plugin must stop hearing workspace events; activate() registers again on enable.
		runCatching { PluginWorkspaceEvents.getInstance().removeAll(pluginId) }
			.onFailure { logger.error("Failed to drop workspace listeners for: $pluginId", it) }
		runCatching {
			val commandService = loadedPlugin.context.services.get(IdeCommandService::class.java)
			if (commandService is IdeCommandServiceImpl) commandService.cancelAllCommands()
		}.onFailure { logger.error("Failed to cancel commands for: $pluginId", it) }
		runCatching {
			val terminalService = loadedPlugin.context.services.get(IdeTerminalService::class.java)
			if (terminalService is IdeTerminalServiceImpl) terminalService.cancelAll()
		}.onFailure { logger.error("Failed to cancel terminal commands for: $pluginId", it) }
		runCatching {
			val templateService = loadedPlugin.context.services.get(IdeTemplateService::class.java)
			if (templateService is IdeTemplateServiceImpl) templateService.cleanupAllTemplates()
		}.onFailure { logger.error("Failed to cleanup templates for: $pluginId", it) }
	}

	/**
	 * Marks [loadedPlugin] disabled and closes its SQLite debugger endpoint service in one step, so the
	 * service is closed exactly when the plugin stops being enabled. A disable that fails before this
	 * point, as when deactivate() throws, leaves the plugin enabled and its service open: enablePlugin
	 * returns early for an enabled plugin, so it could never reopen the service.
	 */
	private fun markDisabled(loadedPlugin: LoadedPlugin) {
		loadedPlugin.context.debuggerEndpointService()?.close()
		loadedPlugin.context.sqlTemplateService()?.close()
		loadedPlugin.isEnabled = false
	}

	/** The plugin's [DebuggerEndpointServiceImpl]. Its services outlive a disable, so it is closed instead. */
	private fun PluginContext.debuggerEndpointService(): DebuggerEndpointServiceImpl? =
		services.get(DebuggerEndpointService::class.java) as? DebuggerEndpointServiceImpl

	/** The plugin's [SqlTemplateServiceImpl], closed and reopened with the debugger endpoint service. */
	private fun PluginContext.sqlTemplateService(): SqlTemplateServiceImpl? =
		services.get(SqlTemplateService::class.java) as? SqlTemplateServiceImpl

	sealed class CrashResult {
		abstract val pluginId: String
		abstract val pluginName: String

		data class Recorded(
			override val pluginId: String,
			override val pluginName: String,
			val crashCount: Int,
		) : CrashResult()

		data class Disabled(
			override val pluginId: String,
			override val pluginName: String,
		) : CrashResult()
	}

	fun recordPluginCrash(pluginId: String): CrashResult {
		val count = crashTracker.recordCrash(pluginId)
		val name = loadedPlugins[pluginId]?.manifest?.name ?: pluginId
		return if (crashTracker.shouldDisable(pluginId)) {
			forceDisablePlugin(pluginId)
			CrashResult.Disabled(pluginId, name)
		} else {
			CrashResult.Recorded(pluginId, name, count)
		}
	}

	fun getLoadedPluginIds(): Set<String> = loadedPlugins.keys.toSet()

	fun getServiceRegistry(): ServiceRegistry = serviceRegistry.asRegistry(SharedServiceRegistry.HOST_PROVIDER_ID)

	/**
	 * Set the activity provider to enable UI operations in plugins. Safe to call at any point in
	 * the lifecycle — plugin services resolve the activity through [delegatingActivityProvider], so
	 * services created before this call still pick up the provider registered here.
	 */
	fun setActivityProvider(provider: ActivityProvider?) {
		this.activityProvider = provider
	}

	fun getCurrentActivity(): Activity? = activityProvider?.getCurrentActivity()

	/**
	 * Set the path validator for validating plugin file access
	 */
	fun setPathValidator(validator: PluginPathValidator?) {
		this.pathValidator = validator
	}

	/**
	 * Set the editor provider to enable plugin access to editor state. Safe to call after
	 * plugins have already loaded — buffered file-change callbacks are replayed on the new
	 * provider and detached from the previous one.
	 */
	fun setEditorProvider(provider: IdeEditorServiceImpl.EditorProvider?) {
		synchronized(editorCallbackLock) {
			val previous = this.editorProvider
			if (previous === provider) return
			fileChangeCallbacks.forEach { detachFileChangeCallback(previous, it) }
			contentChangeCallbacks.forEach { detachContentChangeCallback(previous, it) }
			this.editorProvider = provider
			fileChangeCallbacks.forEach { attachFileChangeCallback(provider, it) }
			contentChangeCallbacks.forEach { attachContentChangeCallback(provider, it) }
		}
	}

	private fun attachFileChangeCallback(
		provider: IdeEditorServiceImpl.EditorProvider?,
		callback: (File?) -> Unit,
	) {
		provider ?: return
		runCatching { provider.addFileChangeCallback(callback) }
			.onFailure { logger.error("Failed to attach file-change callback to editor provider", it) }
	}

	private fun detachFileChangeCallback(
		provider: IdeEditorServiceImpl.EditorProvider?,
		callback: (File?) -> Unit,
	) {
		provider ?: return
		runCatching { provider.removeFileChangeCallback(callback) }
			.onFailure { logger.error("Failed to detach file-change callback from editor provider", it) }
	}

	private fun attachContentChangeCallback(
		provider: IdeEditorServiceImpl.EditorProvider?,
		callback: (String, Int, Int, String) -> Unit,
	) {
		provider ?: return
		runCatching { provider.addContentChangeCallback(callback) }
			.onFailure { logger.error("Failed to attach content-change callback to editor provider", it) }
	}

	private fun detachContentChangeCallback(
		provider: IdeEditorServiceImpl.EditorProvider?,
		callback: (String, Int, Int, String) -> Unit,
	) {
		provider ?: return
		runCatching { provider.removeContentChangeCallback(callback) }
			.onFailure { logger.error("Failed to detach content-change callback from editor provider", it) }
	}

	/**
	 * Save plugin enabled state to persistent storage
	 */
	private fun savePluginState(
		pluginId: String,
		enabled: Boolean,
	) {
		pluginStates[pluginId] = enabled
		statePersistScope.launch {
			statePersistMutex.withLock {
				executeWithErrorHandling("save plugin state", pluginId) {
					val prefsFile = File(context.filesDir, "plugin_states.properties")
					val properties = java.util.Properties()

					if (prefsFile.exists()) {
						prefsFile.inputStream().use { input ->
							properties.load(input)
						}
					}

					properties.setProperty(pluginId, enabled.toString())

					prefsFile.outputStream().use { output ->
						properties.store(output, "Plugin enabled/disabled states")
					}

					logger.debug("Saved plugin state: $pluginId = $enabled")
				}
			}
		}
	}

	/**
	 * Load plugin enabled states from persistent storage
	 */
	private fun loadPluginStates() {
		executeWithErrorHandling("load plugin states") {
			val prefsFile = File(context.filesDir, "plugin_states.properties")
			if (prefsFile.exists()) {
				val properties = java.util.Properties()
				prefsFile.inputStream().use { input ->
					properties.load(input)
				}

				properties.forEach { key, value ->
					val pluginId = key as String
					val enabled = (value as String).toBoolean()
					pluginStates[pluginId] = enabled
					logger.debug("Loaded plugin state: $pluginId = $enabled")
				}
			}
		}
	}

	/**
	 * Get the saved enabled state for a plugin (defaults to true for new plugins)
	 */
	private fun getPluginState(pluginId: String): Boolean = pluginStates[pluginId] ?: true

	private fun removePluginState(pluginId: String) {
		pluginStates.remove(pluginId)
		statePersistScope.launch {
			statePersistMutex.withLock {
				executeWithErrorHandling("remove plugin state", pluginId) {
					val prefsFile = File(context.filesDir, "plugin_states.properties")
					if (prefsFile.exists()) {
						val properties = java.util.Properties()
						prefsFile.inputStream().use { input ->
							properties.load(input)
						}

						properties.remove(pluginId)

						prefsFile.outputStream().use { output ->
							properties.store(output, "Plugin enabled/disabled states")
						}

						logger.debug("Removed plugin state: $pluginId")
					}
				}
			}
		}
	}

	/**
	 * Configure required permissions for project service access
	 */
	fun setProjectServicePermissions(permissions: Set<PluginPermission>) {
		this.projectServicePermissions = permissions
	}

	/**
	 * Create plugin context with  resources
	 */
	private fun createPluginContextWithResources(
		pluginId: String,
		pluginName: String,
		classLoader: ClassLoader,
		permissions: Set<PluginPermission>,
		resourceContext: Context,
	): PluginContext {
		// Create a plugin-specific service registry with permission-validated services
		val pluginServiceRegistry = ServiceRegistryImpl()

		logger.debug("Creating IDE services with resources for plugin: $pluginId")

		// Create services with resource context
		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeProjectService::class.java,
			pluginId,
			"project",
		) {
			IdeProjectServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				projectProvider = projectProvider,
				requiredPermissions = projectServicePermissions,
				pathValidator =
					pathValidator?.let { validator ->
						object : IdeProjectServiceImpl.PathValidator {
							override fun isPathAllowed(path: File): Boolean = validator.isPathAllowed(path)

							override fun getAllowedPaths(): List<String> = validator.getAllowedPaths()
						}
					},
				activityProvider = delegatingActivityProvider,
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeUIService::class.java,
			pluginId,
			"UI",
		) {
			IdeUIServiceImpl(delegatingActivityProvider)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeBuildService::class.java,
			pluginId,
			"build",
		) {
			PluginBuildService(pluginId, permissions)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeLogService::class.java,
			pluginId,
			"log",
		) {
			IdeLogServiceImpl.getInstance()
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeProjectManipulationService::class.java,
			pluginId,
			"project_manipulation",
		) {
			IdeProjectManipulationServiceImpl.getInstance()
		}

		// Tooltip service for showing help documentation
		// Use main app context for tooltip service to access app's tooltip layouts
		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeTooltipService::class.java,
			pluginId,
			"tooltip",
		) {
			IdeTooltipServiceImpl(context, pluginId, delegatingActivityProvider)
		}

		// Editor tab service for plugin editor tab integration
		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeEditorTabService::class.java,
			pluginId,
			"editor_tab",
		) {
			IdeEditorTabServiceImpl(delegatingActivityProvider)
		}

		// File service for editing project files
		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeFileService::class.java,
			pluginId,
			"file",
		) {
			IdeFileServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				pathValidator =
					pathValidator?.let { validator ->
						object : IdeFileServiceImpl.PathValidator {
							override fun isPathAllowed(path: File): Boolean = validator.isPathAllowed(path)

							override fun getAllowedPaths(): List<String> = validator.getAllowedPaths()
						}
					},
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeEnvironmentService::class.java,
			pluginId,
			"environment",
		) {
			IdeEnvironmentServiceImpl(pluginId)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeArchiveService::class.java,
			pluginId,
			"archive",
		) {
			IdeArchiveServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				pathValidator =
					pathValidator?.let { validator ->
						object : IdeFileServiceImpl.PathValidator {
							override fun isPathAllowed(path: File): Boolean = validator.isPathAllowed(path)

							override fun getAllowedPaths(): List<String> = validator.getAllowedPaths()
						}
					},
			)
		}

		// Sidebar service for plugin sidebar slot management
		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeSidebarService::class.java,
			pluginId,
			"sidebar",
		) {
			IdeSidebarServiceImpl(pluginId)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeThemeService::class.java,
			pluginId,
			"theme",
		) {
			IdeThemeServiceImpl(context)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeFeatureFlagService::class.java,
			pluginId,
			"feature_flag",
		) {
			IdeFeatureFlagServiceImpl()
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			DebuggerEndpointService::class.java,
			pluginId,
			"debugger_endpoint",
		) {
			DebuggerEndpointServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				projectRootProvider = ::openProjectRoot,
				sourceProvider = debuggerEndpointSource::get,
				// The only close a plugin loaded as disabled needs: it stays closed through its own
				// initialize() and after, until enablePlugin reopens it.
				startOpen = getPluginState(pluginId),
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeKeymapService::class.java,
			pluginId,
			"keymap",
		) {
			IdeKeymapServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				sourceProvider = keymapSource::get,
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			SqlTemplateService::class.java,
			pluginId,
			"sql_template",
		) {
			SqlTemplateServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				projectRootProvider = ::openProjectRoot,
				// As the debugger endpoint service above: closed through initialize() for a plugin saved as disabled.
				startOpen = getPluginState(pluginId),
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeTemplateService::class.java,
			pluginId,
			"template",
		) {
			IdeTemplateServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				onTemplatesChanged = { templateReloadListener?.invoke() },
				loadedPluginIds = { loadedPlugins.keys },
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeSnippetService::class.java,
			pluginId,
			"snippet",
		) {
			IdeSnippetServiceImpl().apply {
				setRefreshCallback { pid ->
					snippetRefreshListener?.invoke(pid)
				}
			}
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeEditorService::class.java,
			pluginId,
			"editor",
		) {
			IdeEditorServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				editorProvider = delegatingEditorProvider,
				pathValidator =
					pathValidator?.let { validator ->
						object : IdeEditorServiceImpl.PathValidator {
							override fun isPathAllowed(file: File): Boolean = validator.isPathAllowed(file)

							override fun getAllowedPaths(): List<String> = validator.getAllowedPaths()
						}
					},
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeCommandService::class.java,
			pluginId,
			"command",
		) {
			IdeCommandServiceImpl(
				pluginId = pluginId,
				permissions = permissions,
				projectRootProvider = { projectProvider.getCurrentProject()?.rootDir },
				appFilesDir = context.filesDir,
			)
		}

		registerServiceWithErrorHandling(
			pluginServiceRegistry,
			IdeTerminalService::class.java,
			pluginId,
			"terminal",
		) {
			IdeTerminalServiceImpl(
				pluginId = pluginId,
				sessionLabel = pluginName.ifBlank { pluginId },
				permissions = permissions,
				projectRootProvider = { projectProvider.getCurrentProject()?.rootDir },
				appFilesDir = context.filesDir,
			)
		}

		// Note: Phase 2 services (IdeFileService, IdeProjectService, IdeResourceService)
		// have been removed. Use existing services instead:
		// - IdeFileService for file operations (now includes listFiles)
		// - IdeProjectManipulationService for dependency management
		// - IdeBuildService for build operations
		// This maintains binary compatibility with existing plugins.

		// Create PluginContext with resource context
		return PluginContextImpl(
			androidContext = resourceContext, // Use the resource context instead of app context
			services = pluginServiceRegistry,
			eventBus = eventBus,
			logger = PluginLoggerImpl(pluginId, logger),
			resources =
				ResourceManagerImpl(
					pluginId = pluginId,
					pluginsDir = pluginsDir,
					classLoader = classLoader,
					assetManager = resourceContext.assets,
				),
			pluginId = pluginId,
			sharedServices = serviceRegistry,
			lifecycleDispatcher = lifecycleDispatcher,
			pluginInfoProvider = { id ->
				loadedPlugins[id]?.let {
					PluginInfo(it.toPluginMetadata(), it.isEnabled, isLoaded = true)
				}
			},
		)
	}

	/**
	 * Clean up ALL plugin files and cache directories; with [keepData], all but the plugin's data folder
	 */
	private fun cleanupPluginCacheFiles(
		pluginId: String,
		keepData: Boolean,
	) {
		executeWithErrorHandling("cleanup plugin cache files", pluginId) {
			logger.debug("Cleaning up ALL files and cache for plugin: $pluginId")

			if (!keepData) {
				val pluginDir = File(pluginsDir, pluginId)
				// No exists() guard: it follows links, so a dangling link would survive.
				val deleted = pluginDir.deleteWithoutFollowingLinks()
				logger.debug("Deleted plugin directory: ${pluginDir.absolutePath} (success: $deleted)")
			}

			File(context.getDir("plugin_icons", Context.MODE_PRIVATE), pluginId).let { dir ->
				dir.deleteWithoutFollowingLinks()
			}

			// Clean up ART cache files in oat directory
			try {
				val oatDir = File(pluginsDir, "oat")
				if (oatDir.exists() && oatDir.isDirectory) {
					// Not into a link: a file named like this plugin's code could be anywhere it points.
					oatDir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
						// Skips code whose plugin file remains: it is another plugin's.
						if (buildFiles.isLeftoverCompiledCodeOf(pluginId, file)) {
							val deleted = file.deleteRecursively()
							logger.debug("Deleted ART cache: ${file.absolutePath} (success: $deleted)")
						}
					}
				}
			} catch (e: Exception) {
				logger.warn("Failed to cleanup ART cache files for: $pluginId", e)
			}

			// Nothing is swept by a name containing the ID: another plugin's ID, content hash or data
			// can contain it. The plugin's files went by manifest ID in buildFiles.delete().
			logger.debug("Complete plugin cleanup finished for: $pluginId")
		}
	}

	/**
	 * Clean up sidebar actions from the current session's action registry
	 */
	private fun cleanupSidebarActions(pluginId: String) {
		executeWithErrorHandling("cleanup sidebar actions", pluginId) {
			logger.debug("Cleaning up sidebar actions for plugin: $pluginId")

			val plugin = loadedPlugins[pluginId]?.plugin
			if (plugin is UIExtension) {
				val registryClass = Class.forName("org.appdevforall.codeonthego.actions.ActionsRegistry")
				val getInstanceMethod = registryClass.getMethod("getInstance")
				val registry = getInstanceMethod.invoke(null)

				plugin.getSideMenuItems().forEach { navItem ->
					val actionId = "plugin_sidebar_${navItem.id}"
					val unregisterMethod = registryClass.getMethod("unregisterAction", String::class.java)
					val success = unregisterMethod.invoke(registry, actionId) as Boolean
					logger.debug("Unregistered sidebar action: $actionId (success: $success)")
				}

				logger.debug("Sidebar actions cleanup completed for: $pluginId")
			} else {
				logger.debug("Plugin $pluginId does not implement UIExtension, no sidebar actions to cleanup")
			}
		}
	}
}

data class PluginValidation(
	val manifest: PluginManifest,
	val isDebug: Boolean,
	val iconDayEntryExists: Boolean,
	val iconNightEntryExists: Boolean,
)

data class LoadedPlugin(
	val plugin: IPlugin,
	val manifest: PluginManifest,
	val classLoader: ClassLoader,
	val context: PluginContext,
	val apkPath: String,
	var isEnabled: Boolean = true,
	val iconDayPath: String? = null,
	val iconNightPath: String? = null,
	val nativeLibraryDir: File? = null,
)

fun LoadedPlugin.toPluginMetadata(): PluginMetadata =
	manifest.toPluginMetadata().copy(
		iconDayPath = iconDayPath,
		iconNightPath = iconNightPath,
	)

/**
 * Runs [IPlugin.initialize], catching Errors too: a plugin built against a newer plugin API throws
 * [LinkageError] (e.g. NoClassDefFoundError) on an older CoGo, and that must disable the plugin, not
 * crash the app.
 */
internal fun initializePlugin(
	plugin: IPlugin,
	context: PluginContext,
): Result<Boolean> = runCatching { plugin.initialize(context) }

/**
 * Waits at most [timeoutMs] for this mutex. True when the caller now holds it, and must unlock it.
 * The flag is set inside the wait, not taken from its result: the timeout can fire just after
 * lock() returned, and withTimeoutOrNull then reports null for a lock the caller holds. A caller
 * cancelled just after lock() returned gets a CancellationException instead of the flag, so the
 * lock is released here: the caller never learns it held it.
 */
internal suspend fun Mutex.lockWithin(timeoutMs: Long): Boolean {
	var locked = false
	try {
		withTimeoutOrNull(timeoutMs) {
			lock()
			locked = true
		}
	} catch (e: Throwable) {
		if (locked) unlock()
		throw e
	}
	return locked
}
