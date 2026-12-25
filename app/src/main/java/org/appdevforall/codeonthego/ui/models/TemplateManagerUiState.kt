package org.appdevforall.codeonthego.ui.models

import androidx.annotation.StringRes
import org.appdevforall.codeonthego.templates.manager.models.CgtFileItem

data class TemplateManagerUiState(
	val isLoading: Boolean = false,
	val items: List<CgtFileItem> = emptyList(),
) {
	val isEmpty: Boolean
		get() = items.isEmpty() && !isLoading
}

sealed class TemplateManagerUiEvent {
	object LoadTemplates : TemplateManagerUiEvent()

	data class InstallTemplate(
		val item: CgtFileItem,
	) : TemplateManagerUiEvent()

	data class UninstallTemplate(
		val item: CgtFileItem,
	) : TemplateManagerUiEvent()

	data class DeleteDownloadFile(
		val item: CgtFileItem,
	) : TemplateManagerUiEvent()

	data class ShowTemplateDetails(
		val item: CgtFileItem,
	) : TemplateManagerUiEvent()

	data class ShowTemplateList(
		val item: CgtFileItem,
	) : TemplateManagerUiEvent()
}

sealed class TemplateManagerUiEffect {
	data class ShowError(
		@param:StringRes @get:StringRes val messageResId: Int,
		val formatArgs: List<Any> = emptyList(),
		val copyable: Boolean = false,
	) : TemplateManagerUiEffect()

	data class ShowSuccess(
		@param:StringRes @get:StringRes val messageResId: Int,
		val formatArgs: List<Any> = emptyList(),
	) : TemplateManagerUiEffect()

	data class ShowInstallConfirmation(
		val item: CgtFileItem,
	) : TemplateManagerUiEffect()

	/** [bundled]: the template came with the app (ADFA-7240), so the dialog warns about removing it. */
	data class ShowUninstallConfirmation(
		val item: CgtFileItem,
		val bundled: Boolean,
	) : TemplateManagerUiEffect()

	data class ShowDeleteConfirmation(
		val item: CgtFileItem,
	) : TemplateManagerUiEffect()

	data class ShowTemplateDetails(
		val item: CgtFileItem,
	) : TemplateManagerUiEffect()

	data class ShowTemplateList(
		val item: CgtFileItem,
	) : TemplateManagerUiEffect()
}
