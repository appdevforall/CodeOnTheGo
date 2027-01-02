package org.appdevforall.codeonthego.ui.models

import android.net.Uri
import android.os.Parcelable
import androidx.annotation.StringRes
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.plugins.PluginInfo
import org.appdevforall.codeonthego.plugins.PluginMetadata
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import java.io.File

data class PluginManagerUiState(
	val isLoading: Boolean = false,
	val plugins: List<PluginInfo> = emptyList(),
	val isPluginManagerAvailable: Boolean = false,
	val isInstalling: Boolean = false,
	/**
	 * Defaults `true` (optimistic) rather than `false`: the common case is a connected device, and
	 * defaulting offline would flash-hide the discover-add-ons action on every cold start until
	 * [org.appdevforall.codeonthego.utils.ConnectivityObserver] delivers its first (synchronous) value.
	 */
	val isOnline: Boolean = true,
	/** Gradle's offline mode is on: the user chose to work offline. */
	val isOfflineModeEnabled: Boolean = false,
) {
	/** The discover-add-ons action opens a website, so it needs a connection and online mode. */
	val showDiscoverAddons: Boolean
		get() = isOnline && !isOfflineModeEnabled

	val isEmpty: Boolean
		get() = plugins.isEmpty() && !isLoading

	val showEmptyState: Boolean
		get() = isEmpty && isPluginManagerAvailable
}

/**
 * Where a plugin archive to install comes from - either a [Uri] the user picked, or a plain [File]
 * this process already owns. A picked [Uri] is `content://` from SAF (any provider, including
 * third-party ones) or `file://` from the Manager screen's Downloads list; either way it is the
 * user's own file, deleted only after a successful install they asked to clean up. The [File] is
 * the forwarded-`.cgp` case from [org.appdevforall.codeonthego.activities.ExternalFileInstallActivity],
 * which needs no [android.content.ContentResolver] round-trip since it's already a private file.
 *
 * [Parcelable] so the Compose install-confirmation dialog can hold one in `rememberSaveable` and
 * survive rotation. [Uri] is Parcelable outright; [File] is [java.io.Serializable], which
 * `@Parcelize` writes via `writeSerializable`.
 */
sealed class PluginInstallSource : Parcelable {
	@Parcelize
	data class PickedUri(
		val uri: Uri,
	) : PluginInstallSource()

	@Parcelize
	data class LocalFile(
		val file: File,
	) : PluginInstallSource()
}

sealed class PluginManagerUiEvent {
	object LoadPlugins : PluginManagerUiEvent()

	data class EnablePlugin(
		val pluginId: String,
	) : PluginManagerUiEvent()

	data class DisablePlugin(
		val pluginId: String,
	) : PluginManagerUiEvent()

	data class UninstallPlugin(
		val pluginId: String,
	) : PluginManagerUiEvent()

	data class InstallPlugin(
		val source: PluginInstallSource,
		val deleteSourceAfterInstall: Boolean,
	) : PluginManagerUiEvent()

	data class ConfirmOverwrite(
		val source: PluginInstallSource,
		val deleteSourceAfterInstall: Boolean,
	) : PluginManagerUiEvent()

	data class CancelPendingInstall(
		val source: PluginInstallSource,
	) : PluginManagerUiEvent()

	/**
	 * The user picked a `.cgp`: a `content://` [Uri] from the SAF picker, or a `file://` one from
	 * the Manager screen's Downloads list. The forwarded-file
	 * entry point goes straight to [PluginManagerUiEffect.ShowInstallConfirmation] with a
	 * [PluginInstallSource.LocalFile] instead, since it needs no picker round-trip.
	 */
	data class FileSelected(
		val uri: Uri,
	) : PluginManagerUiEvent()

	data class ShowPluginDetails(
		val plugin: PluginInfo,
	) : PluginManagerUiEvent()

	data class OpenPluginReadme(
		val plugin: PluginInfo,
	) : PluginManagerUiEvent()

	data class OpenPluginDocumentation(
		val plugin: PluginInfo,
	) : PluginManagerUiEvent()
}

sealed class PluginManagerUiEffect {
	data class ShowError(
		@param:StringRes @get:StringRes val messageResId: Int,
		val formatArgs: List<Any> = emptyList(),
		val copyable: Boolean = false,
		// The message also takes the app name, after formatArgs (ADFA-7237); the view model has no resources.
		val withAppName: Boolean = false,
	) : PluginManagerUiEffect()

	data class ShowSuccess(
		@param:StringRes @get:StringRes val messageResId: Int,
	) : PluginManagerUiEffect()

	data class ShowPluginDetails(
		val plugin: PluginInfo,
		val offlineDocs: PluginOfflineDocs,
	) : PluginManagerUiEffect()

	/** Opens the local HTML [page] in the help viewer, titled [title]. */
	data class OpenHelpPage(
		val page: File,
		val title: String,
	) : PluginManagerUiEffect()

	/**
	 * Carries a [PluginInstallSource], not a bare [Uri], so both entry points share one dialog:
	 * the SAF pick (a [PluginInstallSource.PickedUri]) and a `.cgp` forwarded from
	 * [org.appdevforall.codeonthego.activities.ExternalFileInstallActivity] (a
	 * [PluginInstallSource.LocalFile]).
	 */
	data class ShowInstallConfirmation(
		val source: PluginInstallSource,
	) : PluginManagerUiEffect()

	data class ShowUninstallConfirmation(
		val plugin: PluginInfo,
	) : PluginManagerUiEffect()

	object ShowRestartPrompt : PluginManagerUiEffect()

	data class ShowOverwriteConfirmation(
		val existing: PluginInfo,
		val incomingMetadata: PluginMetadata,
		val source: PluginInstallSource,
		val deleteSourceAfterInstall: Boolean,
	) : PluginManagerUiEffect()
}

sealed class PluginOperation {
	object None : PluginOperation()

	object Loading : PluginOperation()

	object Installing : PluginOperation()

	data class Enabling(
		val pluginId: String,
	) : PluginOperation()

	data class Disabling(
		val pluginId: String,
	) : PluginOperation()

	data class Uninstalling(
		val pluginId: String,
	) : PluginOperation()
}
