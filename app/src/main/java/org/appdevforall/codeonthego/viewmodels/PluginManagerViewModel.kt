package org.appdevforall.codeonthego.viewmodels

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.plugins.PluginInfo
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import org.appdevforall.codeonthego.repositories.PluginRepository
import org.appdevforall.codeonthego.repositories.PluginStillLoadedException
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.ui.models.PluginInstallSource
import org.appdevforall.codeonthego.ui.models.PluginManagerUiEffect
import org.appdevforall.codeonthego.ui.models.PluginManagerUiEvent
import org.appdevforall.codeonthego.ui.models.PluginManagerUiState
import org.appdevforall.codeonthego.ui.models.PluginOperation
import org.appdevforall.codeonthego.utils.ConnectivityObserver
import org.appdevforall.codeonthego.utils.EditorDecorationBridge
import org.appdevforall.codeonthego.utils.InstallTempFiles
import org.appdevforall.codeonthego.utils.LastValueGate
import org.appdevforall.codeonthego.utils.UriFileImporter
import org.appdevforall.codeonthego.utils.getFileName
import java.io.File

/**
 * ViewModel for the Plugin Manager screen
 * Manages UI state and business logic using MVVM pattern
 */
class PluginManagerViewModel(
	private val pluginRepository: PluginRepository,
	private val contentResolver: ContentResolver,
	private val filesDir: File,
	private val connectivityObserver: ConnectivityObserver,
	// Gradle's offline mode (Build & Run preferences). A function so tests need no preferences.
	private val isOfflineModeEnabled: () -> Boolean,
) : ViewModel() {
	private companion object {
		private const val TAG = "PluginManagerViewModel"
	}

	// Tracks the last forwarded-install file path (from ExternalFileInstallActivity) this
	// instance has already shown a dialog for. Survives rotation (same ViewModel instance, via
	// the ViewModelStore) so the dialog isn't re-popped on every rotation, but resets on process
	// death (a fresh instance is created), so a process-death-recreated PluginManagerActivity
	// still shows the dialog instead of silently dropping the forwarded install.
	private val pendingInstallGate = LastValueGate<String>()

	// Completed once the first loadPlugins() call (from init{}) has concluded, successfully or
	// not. resolveInstallConflict() awaits this before consulting _uiState.value.plugins, so an
	// install confirmed immediately after a cold start can't race the async plugin-list load and
	// skip the same-ID signature check by seeing an still-empty list.
	private val initialLoadCompleted = CompletableDeferred<Unit>()

	/**
	 * Entry point for a `.cgp` forwarded from
	 * [org.appdevforall.codeonthego.activities.ExternalFileInstallActivity], by absolute path.
	 *
	 * Emits [PluginManagerUiEffect.ShowInstallConfirmation] with a
	 * [PluginInstallSource.LocalFile], so the forwarded install reuses the same confirmation
	 * dialog the SAF pick does rather than a second, parallel one.
	 *
	 * [pendingInstallGate] is the idempotency check rather than an Activity `savedInstanceState`
	 * check, because it is what correctly distinguishes "already shown after a rotation" (same
	 * ViewModel instance, gate still holds the path) from "never shown because the process died"
	 * (fresh ViewModel, gate empty, dialog must still appear). The `exists()` probe runs on IO:
	 * this is called from `onCreate`/`onNewIntent`, and a missing file is legitimate if
	 * `InstallTempFiles`' stale-file sweep already removed the temp copy.
	 */
	fun onPendingInstallFile(filePath: String) {
		if (!pendingInstallGate.consume(filePath)) return
		viewModelScope.launch {
			val file = File(filePath)
			if (withContext(Dispatchers.IO) { file.exists() }) {
				_uiEffect.send(
					PluginManagerUiEffect.ShowInstallConfirmation(PluginInstallSource.LocalFile(file)),
				)
			} else {
				_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_plugin_file_not_found))
			}
		}
	}

	// Mutable state for internal updates
	private val _uiState =
		MutableStateFlow(
			PluginManagerUiState(
				isPluginManagerAvailable = pluginRepository.isPluginManagerAvailable(),
			),
		)

	// Public read-only state
	val uiState: StateFlow<PluginManagerUiState> = _uiState.asStateFlow()

	// Channel for one-time UI effects. Buffered (not rendezvous): a synchronous decision path
	// (e.g. handlePendingInstallExtra()'s effect right after onCreate()/onNewIntent()) can
	// otherwise complete before the Activity's collector actually attaches, silently dropping the
	// effect - see ExternalFileInstallViewModel's identical reasoning for its own uiEffect.
	private val _uiEffect = Channel<PluginManagerUiEffect>(capacity = Channel.BUFFERED)
	val uiEffect = _uiEffect.receiveAsFlow()

	// Current operation tracking
	private val _currentOperation = MutableStateFlow<PluginOperation>(PluginOperation.None)
	val currentOperation: StateFlow<PluginOperation> = _currentOperation.asStateFlow()

	init {
		loadPlugins()

		// The discover-add-ons action opens a URL and has no offline fallback (ADFA-5646) - drive
		// its visibility from live connectivity rather than a one-time check, so it hides the
		// moment the device goes offline instead of only failing the next time it's tapped.
		// The preference is read with each value. It is set in Preferences, which is reached only by
		// leaving this screen, so a change always meets a new ViewModel.
		viewModelScope.launch {
			connectivityObserver.observe().collect { online ->
				_uiState.update { it.copy(isOnline = online, isOfflineModeEnabled = isOfflineModeEnabled()) }
			}
		}
	}

	/**
	 * Handle UI events
	 */
	fun onEvent(event: PluginManagerUiEvent) {
		when (event) {
			is PluginManagerUiEvent.LoadPlugins -> {
				loadPlugins()
			}

			is PluginManagerUiEvent.EnablePlugin -> {
				enablePlugin(event.pluginId)
			}

			is PluginManagerUiEvent.DisablePlugin -> {
				disablePlugin(event.pluginId)
			}

			is PluginManagerUiEvent.UninstallPlugin -> {
				showUninstallConfirmation(event.pluginId)
			}

			is PluginManagerUiEvent.InstallPlugin -> {
				installPlugin(
					event.source,
					event.deleteSourceAfterInstall,
				)
			}

			is PluginManagerUiEvent.ConfirmOverwrite -> {
				installPlugin(
					event.source,
					event.deleteSourceAfterInstall,
					checkConflict = false,
				)
			}

			is PluginManagerUiEvent.CancelPendingInstall -> {
				// Only a forwarded LocalFile (our own disposable temp copy) is cleaned up here -
				// nothing was installed, so a user-picked PickedUri source is never touched on
				// decline (deletion there only ever happens after a *successful* install,
				// matching the "delete after install" checkbox's label - there's no flag to
				// consult here since a decline never installs anything).
				viewModelScope.launch { deleteIfLocalFile(event.source) }
			}

			is PluginManagerUiEvent.FileSelected -> {
				handleFileSelected(event.uri)
			}

			is PluginManagerUiEvent.ShowPluginDetails -> {
				showPluginDetails(event.plugin)
			}

			is PluginManagerUiEvent.OpenPluginReadme -> {
				openOfflineDocsPage(event.plugin, pluginRepository::prepareReadmePage)
			}

			is PluginManagerUiEvent.OpenPluginDocumentation -> {
				openOfflineDocsPage(event.plugin, pluginRepository::prepareDocumentationPage)
			}
		}
	}

	/**
	 * Load all plugins
	 */
	private fun loadPlugins() {
		if (!pluginRepository.isPluginManagerAvailable()) {
			_uiState.update { it.copy(isPluginManagerAvailable = false) }
			initialLoadCompleted.complete(Unit)
			return
		}

		viewModelScope.launch {
			_currentOperation.value = PluginOperation.Loading
			_uiState.update { it.copy(isLoading = true) }

			pluginRepository
				.getAllPlugins()
				.onSuccess { plugins ->
					Log.d(TAG, "Loaded ${plugins.size} plugins")
					_uiState.update {
						it.copy(
							isLoading = false,
							plugins = plugins,
							isPluginManagerAvailable = true,
						)
					}
				}.onFailure { exception ->
					Log.e(TAG, "Failed to load plugins", exception)
					_uiState.update {
						it.copy(isLoading = false)
					}
					_uiEffect.send(
						PluginManagerUiEffect.ShowError(
							R.string.msg_plugin_load_failed,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}

			// Keep the editor decoration providers in sync with the enabled plugin set.
			EditorDecorationBridge.refresh()

			_currentOperation.value = PluginOperation.None
			// A no-op if already completed by an earlier loadPlugins() call - only the first
			// call's outcome matters for initialLoadCompleted's purpose.
			initialLoadCompleted.complete(Unit)
		}
	}

	/**
	 * Enable a plugin
	 */
	private fun enablePlugin(pluginId: String) {
		viewModelScope.launch {
			_currentOperation.value = PluginOperation.Enabling(pluginId)

			pluginRepository
				.enablePlugin(pluginId)
				.onSuccess { success ->
					if (success) {
						Log.d(TAG, "Plugin enabled successfully: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowSuccess(R.string.msg_plugin_enabled))
						loadPlugins()
					} else {
						Log.w(TAG, "Failed to enable plugin: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_plugin_enable_failed))
					}
				}.onFailure { exception ->
					Log.e(TAG, "Error enabling plugin: $pluginId", exception)
					_uiEffect.send(
						PluginManagerUiEffect.ShowError(
							R.string.msg_plugin_enable_error,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}

			_currentOperation.value = PluginOperation.None
		}
	}

	/**
	 * Disable a plugin
	 */
	private fun disablePlugin(pluginId: String) {
		viewModelScope.launch {
			_currentOperation.value = PluginOperation.Disabling(pluginId)

			pluginRepository
				.disablePlugin(pluginId)
				.onSuccess { success ->
					if (success) {
						Log.d(TAG, "Plugin disabled successfully: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowSuccess(R.string.msg_plugin_disabled))
						loadPlugins()
					} else {
						Log.w(TAG, "Failed to disable plugin: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_plugin_disable_failed))
					}
				}.onFailure { exception ->
					Log.e(TAG, "Error disabling plugin: $pluginId", exception)
					_uiEffect.send(
						PluginManagerUiEffect.ShowError(
							R.string.msg_plugin_disable_error,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}

			_currentOperation.value = PluginOperation.None
		}
	}

	/**
	 * Show uninstall confirmation dialog
	 */
	private fun showUninstallConfirmation(pluginId: String) {
		val plugin = _uiState.value.plugins.find { it.metadata.id == pluginId }
		if (plugin != null) {
			viewModelScope.launch {
				_uiEffect.send(PluginManagerUiEffect.ShowUninstallConfirmation(plugin))
			}
		}
	}

	/**
	 * Uninstall a plugin (called after confirmation)
	 */
	fun confirmUninstallPlugin(pluginId: String) {
		viewModelScope.launch {
			_currentOperation.value = PluginOperation.Uninstalling(pluginId)

			pluginRepository
				.uninstallPlugin(pluginId)
				.onSuccess { success ->
					if (success) {
						Log.d(TAG, "Plugin uninstalled successfully: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowSuccess(R.string.msg_plugin_uninstalled))
						loadPlugins()
						_uiEffect.send(PluginManagerUiEffect.ShowRestartPrompt)
					} else {
						Log.w(TAG, "Failed to uninstall plugin: $pluginId")
						_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_plugin_uninstall_failed))
					}
				}.onFailure { exception ->
					Log.e(TAG, "Error uninstalling plugin: $pluginId", exception)
					_uiEffect.send(
						PluginManagerUiEffect.ShowError(
							R.string.msg_plugin_uninstall_error,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}

			_currentOperation.value = PluginOperation.None
		}
	}

	private fun installPlugin(
		source: PluginInstallSource,
		deleteSourceAfterInstall: Boolean,
		checkConflict: Boolean = true,
	) {
		viewModelScope.launch {
			_currentOperation.value = PluginOperation.Installing
			_uiState.update { it.copy(isInstalling = true) }

			// ownedTempFile (the PickedUri case's own temp copy) is what the `finally` block
			// below cleans up unconditionally. Note pluginRepository.installPluginFromFile()
			// itself unconditionally deletes whatever `pluginFile` it's given once that's copied
			// into the plugins directory - that's pre-existing behavior this function doesn't
			// control (it also affects InstallFileAction.kt's direct callers). What
			// deleteSourceAfterInstall/deleteInstallSource governs below is the *original*
			// source's lifecycle instead: a user-picked PickedUri is only ever deleted after a
			// successful install (see the onSuccess/onFailure split below), while a forwarded
			// LocalFile temp copy is always cleaned up regardless of outcome.
			var ownedTempFile: File? = null
			var pluginFile: File? = null

			try {
				if (checkConflict) {
					// See initialLoadCompleted's kdoc: guarantees _uiState.value.plugins reflects
					// the real installed set before resolveInstallConflict() checks it below.
					initialLoadCompleted.await()
				}

				pluginFile =
					when (source) {
						is PluginInstallSource.LocalFile -> {
							source.file
						}

						is PluginInstallSource.PickedUri -> {
							withContext(Dispatchers.IO) {
								val fileName = UriFileImporter.getDisplayName(contentResolver, source.uri)
								val extension =
									if (fileName?.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true) == true) {
										PLUGIN_ARCHIVE_EXTENSION
									} else {
										"apk"
									}
								val tempFile = InstallTempFiles.newTempFile(filesDir, "temp_plugin", extension)
								// Assigned immediately (a plain, non-suspending write), before the
								// suspending copy below - so a cancellation landing mid-copy still
								// leaves ownedTempFile pointing at the file for `finally` to clean
								// up. Assigning only after this whole block returns (e.g. via
								// `.also{}` on the block's result) would miss that window: a
								// cancellation right as the block finishes makes withContext throw
								// instead of returning, so the assignment would never run.
								ownedTempFile = tempFile

								UriFileImporter.copyUriToFile(contentResolver, source.uri, tempFile) {
									Exception("Cannot open file")
								}
								tempFile
							}
						}
					}

				if (checkConflict && resolveInstallConflict(pluginFile, source, deleteSourceAfterInstall)) {
					return@launch
				}

				pluginRepository
					.installPluginFromFile(pluginFile)
					.onSuccess {
						Log.d(TAG, "Plugin installed successfully")
						_uiEffect.send(PluginManagerUiEffect.ShowSuccess(R.string.msg_plugin_installed))
						loadPlugins()
						_uiEffect.send(PluginManagerUiEffect.ShowRestartPrompt)

						if (deleteSourceAfterInstall) {
							deleteInstallSource(source)
						}
					}.onFailure { exception ->
						Log.e(TAG, "Failed to install plugin", exception)
						_uiEffect.send(
							if (exception is PluginStillLoadedException) {
								PluginManagerUiEffect.ShowError(
									R.string.msg_plugin_install_still_loaded,
									listOf(exception.pluginId),
									withAppName = true,
								)
							} else {
								PluginManagerUiEffect.ShowError(
									R.string.msg_plugin_install_failed,
									listOf(exception.message ?: ""),
									copyable = true,
								)
							},
						)
						// A failed install deletes nothing but our own disposable temp copy - a
						// user-picked PickedUri is preserved so they can retry, matching
						// deleteSourceAfterInstall's "delete after install [succeeds]" meaning.
						deleteIfLocalFile(source)
					}
			} catch (e: CancellationException) {
				// Matches the "always cleaned up regardless of outcome" comment above: cancellation
				// is itself an outcome the forwarded temp file must not survive.
				withContext(NonCancellable) { deleteIfLocalFile(source) }
				throw e
			} catch (exception: Exception) {
				Log.e(TAG, "Error installing plugin from URI", exception)
				_uiEffect.send(
					PluginManagerUiEffect.ShowError(
						R.string.msg_plugin_install_failed,
						listOf(exception.message ?: ""),
						copyable = true,
					),
				)
				deleteIfLocalFile(source)
			} finally {
				ownedTempFile?.let { file ->
					withContext(NonCancellable + Dispatchers.IO) {
						if (file.exists()) {
							file.delete()
						}
					}
				}
				_uiState.update { it.copy(isInstalling = false) }
				_currentOperation.value = PluginOperation.None
			}
		}
	}

	private suspend fun resolveInstallConflict(
		pluginFile: File,
		source: PluginInstallSource,
		deleteSourceAfterInstall: Boolean,
	): Boolean {
		val incoming = pluginRepository.getPluginMetadataFromFile(pluginFile).getOrNull()
		if (incoming == null) {
			Log.w(TAG, "Failed to read plugin metadata from ${pluginFile.name}; aborting install")
			_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_plugin_invalid_file))
			deleteIfLocalFile(source)
			return true
		}

		val existing =
			_uiState.value.plugins.find { it.metadata.id == incoming.id }
				?: return false

		val signaturesMatch =
			pluginRepository
				.haveMatchingSignatures(pluginFile, existing.metadata.id)
				.getOrDefault(false)

		if (!signaturesMatch) {
			_uiEffect.send(
				PluginManagerUiEffect.ShowError(
					R.string.msg_plugin_signature_mismatch,
					listOf(existing.metadata.name),
				),
			)
			deleteIfLocalFile(source)
			return true
		}

		// Deliberately don't delete the source yet: the user still needs to choose Replace or
		// Cancel. ConfirmOverwrite re-runs installPlugin() to consume it on Replace;
		// CancelPendingInstall cleans it up if they back out instead.
		_uiEffect.send(
			PluginManagerUiEffect.ShowOverwriteConfirmation(
				existing = existing,
				incomingMetadata = incoming,
				source = source,
				deleteSourceAfterInstall = deleteSourceAfterInstall,
			),
		)
		return true
	}

	/** A user-picked PickedUri is only ever deleted after a successful install (matching the
	 * "delete after install" checkbox's label) - a forwarded LocalFile temp copy is disposable
	 * regardless of outcome, so it's the only source type any non-success path cleans up here. */
	private suspend fun deleteIfLocalFile(source: PluginInstallSource) {
		if (source is PluginInstallSource.LocalFile) {
			deleteInstallSource(source)
		}
	}

	private suspend fun deleteInstallSource(source: PluginInstallSource) {
		when (source) {
			is PluginInstallSource.LocalFile -> {
				withContext(Dispatchers.IO) {
					if (source.file.exists() && !source.file.delete()) {
						Log.w(TAG, "Failed to delete forwarded install file: ${source.file.absolutePath}")
					}
				}
			}

			is PluginInstallSource.PickedUri -> {
				deleteSourceDocument(source.uri)
			}
		}
	}

	private suspend fun deleteSourceDocument(uri: Uri) {
		withContext(Dispatchers.IO) {
			try {
				// A pick from the Manager screen's Downloads list is a file:// URI, which
				// DocumentsContract cannot delete (ADFA-6729).
				val deleted =
					if (uri.scheme == ContentResolver.SCHEME_FILE) {
						File(checkNotNull(uri.path) { "file URI without a path: $uri" }).delete()
					} else {
						DocumentsContract.deleteDocument(contentResolver, uri)
					}
				if (!deleted) {
					_uiEffect.send(
						PluginManagerUiEffect.ShowError(R.string.msg_source_delete_failed),
					)
				}
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				Log.w(TAG, "Failed to delete source document", e)
				_uiEffect.send(
					PluginManagerUiEffect.ShowError(R.string.msg_source_delete_failed),
				)
			}
		}
	}

	/**
	 * Validate the picked plugin file's name off the main thread (querying a `content://` URI's
	 * display name is a `ContentResolver` IPC call) and route to install confirmation or an error.
	 *
	 * A user pick (`content://` from SAF, or `file://` from the Downloads list) becomes a
	 * [PluginInstallSource.PickedUri];
	 * the forwarded-file path emits [PluginManagerUiEffect.ShowInstallConfirmation] with a
	 * [PluginInstallSource.LocalFile] directly and never comes through here.
	 */
	private fun handleFileSelected(uri: Uri) {
		viewModelScope.launch {
			val isSupported =
				withContext(Dispatchers.IO) {
					uri.getFileName(contentResolver).endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true)
				}

			if (isSupported) {
				_uiEffect.send(
					PluginManagerUiEffect.ShowInstallConfirmation(PluginInstallSource.PickedUri(uri)),
				)
			} else {
				_uiEffect.send(PluginManagerUiEffect.ShowError(R.string.msg_unsupported_plugin_file))
			}
		}
	}

	/**
	 * Show plugin details
	 */
	private fun showPluginDetails(plugin: PluginInfo) {
		viewModelScope.launch {
			val offlineDocs =
				pluginRepository.getOfflineDocs(plugin.metadata.id).getOrElse { exception ->
					showOfflineDocsError(exception)
					PluginOfflineDocs(hasReadme = false, hasDocumentation = false)
				}
			_uiEffect.send(PluginManagerUiEffect.ShowPluginDetails(plugin, offlineDocs))
		}
	}

	private fun openOfflineDocsPage(
		plugin: PluginInfo,
		preparePage: suspend (pluginId: String) -> Result<File>,
	) {
		viewModelScope.launch {
			preparePage(plugin.metadata.id)
				.onSuccess { page -> _uiEffect.send(PluginManagerUiEffect.OpenHelpPage(page, plugin.metadata.name)) }
				.onFailure { exception -> showOfflineDocsError(exception) }
		}
	}

	private suspend fun showOfflineDocsError(exception: Throwable) {
		_uiEffect.send(
			PluginManagerUiEffect.ShowError(
				R.string.msg_plugin_docs_failed,
				listOf(exception.message ?: exception.toString()),
				copyable = true,
			),
		)
	}

	/**
	 * Check if a specific plugin operation is in progress
	 */
	fun isPluginOperationInProgress(pluginId: String): Boolean =
		when (val operation = _currentOperation.value) {
			is PluginOperation.Enabling -> operation.pluginId == pluginId
			is PluginOperation.Disabling -> operation.pluginId == pluginId
			is PluginOperation.Uninstalling -> operation.pluginId == pluginId
			else -> false
		}
}
