package org.appdevforall.codeonthego.viewmodels

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.repositories.TemplateRepository
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.templates.manager.models.CgtFileItem
import org.appdevforall.codeonthego.templates.manager.models.displayName
import org.appdevforall.codeonthego.ui.models.TemplateManagerUiEffect
import org.appdevforall.codeonthego.ui.models.TemplateManagerUiEvent
import org.appdevforall.codeonthego.ui.models.TemplateManagerUiState

/**
 * ViewModel for the Templates tab. Same UDF shape as [PluginManagerViewModel].
 */
class TemplateManagerViewModel(
	private val templateRepository: TemplateRepository,
	collectionInstalls: Flow<Unit>,
	// Whether an installed template file (by file name) came with the app (ADFA-7240). Reads a file, so IO only.
	private val isBundledTemplate: (String) -> Boolean,
) : ViewModel() {
	private companion object {
		private const val TAG = "TemplateManagerViewModel"
	}

	private val _uiState = MutableStateFlow(TemplateManagerUiState())
	val uiState: StateFlow<TemplateManagerUiState> = _uiState.asStateFlow()

	private val _uiEffect = Channel<TemplateManagerUiEffect>(Channel.BUFFERED)
	val uiEffect = _uiEffect.receiveAsFlow()

	private var loadJob: Job? = null

	init {
		loadTemplates()
		// A .cgt opened from outside the app installs in ExternalFileInstallActivity, which then
		// finishes back to this screen without telling it (ADFA-6967). Reload on every install
		// instead, whichever screen ran it.
		viewModelScope.launch { collectionInstalls.collect { loadTemplates() } }
	}

	fun onEvent(event: TemplateManagerUiEvent) {
		when (event) {
			is TemplateManagerUiEvent.LoadTemplates -> loadTemplates()
			is TemplateManagerUiEvent.InstallTemplate -> showInstallConfirmation(event.item)
			is TemplateManagerUiEvent.UninstallTemplate -> showUninstallConfirmation(event.item)
			is TemplateManagerUiEvent.DeleteDownloadFile -> showDeleteConfirmation(event.item)
			is TemplateManagerUiEvent.ShowTemplateDetails -> showTemplateDetails(event.item)
			is TemplateManagerUiEvent.ShowTemplateList -> showTemplateList(event.item)
		}
	}

	/**
	 * Scans finish in any order, so a reload cancels the scan it supersedes; otherwise an earlier
	 * scan finishing last would overwrite the newer list (e.g. hide a collection that just
	 * installed). The repository rethrows cancellation, so a cancelled scan never reaches the state.
	 */
	private fun loadTemplates() {
		loadJob?.cancel()
		loadJob =
			viewModelScope.launch {
				_uiState.update { it.copy(isLoading = true) }

				templateRepository
					.listTemplateFiles()
					.onSuccess { items ->
						Log.d(TAG, "Loaded ${items.size} template files")
						_uiState.update { it.copy(isLoading = false, items = items) }
					}.onFailure { exception ->
						Log.e(TAG, "Failed to load template files", exception)
						_uiState.update { it.copy(isLoading = false) }
						_uiEffect.send(
							TemplateManagerUiEffect.ShowError(
								R.string.msg_template_load_failed,
								listOf(exception.message ?: ""),
								copyable = true,
							),
						)
					}
			}
	}

	private fun showInstallConfirmation(item: CgtFileItem) {
		viewModelScope.launch {
			_uiEffect.send(TemplateManagerUiEffect.ShowInstallConfirmation(item))
		}
	}

	/**
	 * Installs a Downloads template (called after confirmation). Install copies, so the Downloads
	 * original is kept unless [deleteSourceAfterInstall] - the same choice the Plugins tab offers.
	 * A failed delete is reported but doesn't undo the install, matching the Plugins tab.
	 */
	fun confirmInstallTemplate(
		item: CgtFileItem,
		deleteSourceAfterInstall: Boolean,
	) {
		viewModelScope.launch {
			_uiState.update { it.copy(isLoading = true) }
			templateRepository
				.installTemplate(item)
				.onSuccess {
					Log.d(TAG, "Template installed successfully: ${item.name}")
					_uiEffect.send(
						TemplateManagerUiEffect.ShowSuccess(
							R.string.msg_template_installed,
							listOf(item.displayName),
						),
					)
					if (deleteSourceAfterInstall) {
						templateRepository.deleteDownloadFile(item).onFailure {
							_uiEffect.send(TemplateManagerUiEffect.ShowError(R.string.msg_source_delete_failed))
						}
					}
					// loadTemplates() clears isLoading once the post-install rescan completes, so the
					// indicator stays up continuously across both phases instead of flickering off
					// between them.
					loadTemplates()
				}.onFailure { exception ->
					Log.e(TAG, "Failed to install template: ${item.name}", exception)
					_uiState.update { it.copy(isLoading = false) }
					_uiEffect.send(
						TemplateManagerUiEffect.ShowError(
							R.string.msg_template_install_failed,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}
		}
	}

	private fun showUninstallConfirmation(item: CgtFileItem) {
		viewModelScope.launch {
			val bundled = item.installed && withContext(Dispatchers.IO) { isBundledTemplate(item.file.name) }
			_uiEffect.send(TemplateManagerUiEffect.ShowUninstallConfirmation(item, bundled))
		}
	}

	/** Uninstalls [item] (called after [TemplateManagerUiEffect.ShowUninstallConfirmation] is confirmed). */
	fun confirmUninstallTemplate(item: CgtFileItem) {
		viewModelScope.launch {
			_uiState.update { it.copy(isLoading = true) }
			templateRepository
				.uninstallTemplate(item)
				.onSuccess {
					Log.d(TAG, "Template uninstalled successfully: ${item.name}")
					_uiEffect.send(TemplateManagerUiEffect.ShowSuccess(R.string.msg_template_uninstalled))
					loadTemplates()
				}.onFailure { exception ->
					Log.e(TAG, "Failed to uninstall template: ${item.name}", exception)
					_uiState.update { it.copy(isLoading = false) }
					_uiEffect.send(
						TemplateManagerUiEffect.ShowError(
							R.string.msg_template_uninstall_failed,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}
		}
	}

	private fun showDeleteConfirmation(item: CgtFileItem) {
		viewModelScope.launch {
			_uiEffect.send(TemplateManagerUiEffect.ShowDeleteConfirmation(item))
		}
	}

	/** Deletes a not-installed template's Downloads file (called after confirmation). */
	fun confirmDeleteDownloadFile(item: CgtFileItem) {
		viewModelScope.launch {
			_uiState.update { it.copy(isLoading = true) }
			templateRepository
				.deleteDownloadFile(item)
				.onSuccess {
					Log.d(TAG, "Deleted download file: ${item.name}")
					_uiEffect.send(TemplateManagerUiEffect.ShowSuccess(R.string.msg_template_deleted))
					loadTemplates()
				}.onFailure { exception ->
					Log.e(TAG, "Failed to delete download file: ${item.name}", exception)
					_uiState.update { it.copy(isLoading = false) }
					_uiEffect.send(
						TemplateManagerUiEffect.ShowError(
							R.string.msg_template_delete_failed,
							listOf(exception.message ?: ""),
							copyable = true,
						),
					)
				}
		}
	}

	private fun showTemplateDetails(item: CgtFileItem) {
		viewModelScope.launch {
			_uiEffect.send(TemplateManagerUiEffect.ShowTemplateDetails(item))
		}
	}

	private fun showTemplateList(item: CgtFileItem) {
		viewModelScope.launch {
			_uiEffect.send(TemplateManagerUiEffect.ShowTemplateList(item))
		}
	}
}
