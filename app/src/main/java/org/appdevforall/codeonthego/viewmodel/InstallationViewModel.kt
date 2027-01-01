
package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.sentry.Sentry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.assets.AssetsInstallationHelper
import org.appdevforall.codeonthego.assets.SetupMarker
import org.appdevforall.codeonthego.assets.SetupProgress
import org.appdevforall.codeonthego.assets.addons.BundledAddonsRecord
import org.appdevforall.codeonthego.assets.addons.BundledPluginStartup
import org.appdevforall.codeonthego.assets.addons.recordLoadFailures
import org.appdevforall.codeonthego.events.InstallationEvent
import org.appdevforall.codeonthego.models.StorageInfo
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.core.addonFailureReason
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.bytesToGigabytes
import org.appdevforall.codeonthego.utils.getMinimumStorageNeeded
import org.appdevforall.codeonthego.utils.gigabytesToBytes
import org.appdevforall.codeonthego.utils.withStopWatch
import org.appdevforall.codeonthego.viewmodel.InstallationState.InstallationComplete
import org.appdevforall.codeonthego.viewmodel.InstallationState.InstallationError
import org.appdevforall.codeonthego.viewmodel.InstallationState.InstallationGranted
import org.appdevforall.codeonthego.viewmodel.InstallationState.InstallationPending
import org.appdevforall.codeonthego.viewmodel.InstallationState.Installing
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException

// Loading plugins can hang in a plugin's own start-up. The same limit as BUNDLE_LOAD_TIMEOUT_MS,
// which covers the later starts.
private const val PLUGIN_START_TIMEOUT_MS = 60_000L

// All-default constructor, so the default ViewModel factory still finds a no-arg one.
class InstallationViewModel(
	private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
	private val startBundledPlugins: suspend (Context) -> Unit = { startBundledPluginsWithManager(it) },
) : ViewModel() {
	private val log = LoggerFactory.getLogger(InstallationViewModel::class.java)

	private val _state = MutableStateFlow<InstallationState>(InstallationPending)
	val state: StateFlow<InstallationState> = _state.asStateFlow()

	private val _installationProgress = MutableStateFlow<SetupProgress?>(null)
	val installationProgress: StateFlow<SetupProgress?> = _installationProgress.asStateFlow()

	/** When the running setup started, on the [SystemClock.elapsedRealtime] clock. */
	var setupStartedAt = 0L
		private set

	/**
	 * True while setup runs and after it failed. The JDK and the SDK are in place minutes before setup
	 * ends, and a failure can delete the JDK while the provider still lists it, so finding both proves
	 * nothing in these states.
	 */
	val isSetupUnfinished: Boolean
		get() = _state.value is Installing || _state.value is InstallationError

	/**
	 * Whether the user has been told why the last setup failed. Kept here, not in the screen, because
	 * a font size or dark mode change recreates the screen, and a retry can fail with no screen started.
	 */
	var isFailureShown = false

	private val _events = MutableSharedFlow<InstallationEvent>()
	val events = _events.asSharedFlow()

	fun onPermissionsUpdated(allGranted: Boolean) {
		if (allGranted && _state.value is InstallationPending) {
			_state.update { InstallationGranted }
		} else if (!allGranted && _state.value is InstallationGranted) {
			_state.update { InstallationPending }
		}
	}

	fun startIdeSetup(context: Context) {
		if (_state.value is Installing) {
			log.warn("IDE setup is already in progress. Ignoring new request.")
			return
		}

		val isRetry = isSetupUnfinished

		// Set before launching, so that a retry shows its progress at once instead of the previous
		// attempt's error, and OnboardingActivity knows not to leave while setup runs.
		_installationProgress.value = null
		isFailureShown = false
		setupStartedAt = SystemClock.elapsedRealtime()
		_state.update { Installing() }

		// The setup outlives the screen that starts it, and installing the bundled add-ons reads
		// their APKs on an IO thread, where the platform package parser keeps the caller's
		// PackageManager in a ThreadLocal: an activity context there leaks the activity. The
		// caller's configuration keeps its messages in the in-app language, which below Android
		// 13 AppCompat applies to activities only.
		val appContext = context.applicationContext.createConfigurationContext(context.resources.configuration)

		viewModelScope.launch {
			lowStorageMessage(appContext)?.let { message ->
				_state.update { InstallationError(message) }
				return@launch
			}
			if (!isRetry && withContext(ioDispatcher) { checkToolsIsInstalled() }) {
				// Tools already installed
				_state.update { InstallationComplete }
				return@launch
			}
			try {
				withContext(ioDispatcher) {
					val result =
						withStopWatch("Assets installation") {
							AssetsInstallationHelper.install(appContext) { progress ->
								_installationProgress.value = progress
							}
						}

					log.info("Assets installation result: {}", result)

					when (result) {
						is AssetsInstallationHelper.Result.Success -> {
							val distributionProvider = IJdkDistributionProvider.getInstance()
							distributionProvider.loadDistributions()

							startBundledPluginsInTime(appContext)

							_state.update { InstallationComplete }
						}

						is AssetsInstallationHelper.Result.Failure -> {
							if (result.shouldReportToGlitchTip) {
								result.cause?.let { Sentry.captureException(it) }
							}
							val errorMsg =
								result.errorMessage
									?: appContext.getString(R.string.title_installation_failed)
							_state.update {
								InstallationError(errorMsg)
							}
						}
					}
				}
			} catch (e: Exception) {
				if (e is CancellationException) {
					_state.update { InstallationPending }
					throw e
				}
				Sentry.captureException(e)
				log.error("IDE setup installation failed", e)
				val errorMsg = e.message ?: appContext.getString(R.string.unknown_error)
				_state.update {
					InstallationError(errorMsg)
				}
			}
		}
	}

	/**
	 * Starts the plugins from the build's bundle; the setup completes whatever they do. The user
	 * cannot leave the setup screen until it completes, so a plugin that hangs is not waited for
	 * after [PLUGIN_START_TIMEOUT_MS]. The start is a job of its own because a plugin that blocks its
	 * thread ignores cancellation, and a timeout around the call itself would never return.
	 */
	private suspend fun startBundledPluginsInTime(context: Context) {
		val start =
			viewModelScope.launch(ioDispatcher) {
				try {
					startBundledPlugins(context)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.warn("Could not start the bundled plugins", e)
				}
			}
		if (withTimeoutOrNull(PLUGIN_START_TIMEOUT_MS) { start.join() } == null) {
			log.warn("The bundled plugins are still starting; completing the setup without them")
		}
	}

	fun isSetupComplete(): Boolean = !isSetupUnfinished && checkToolsIsInstalled()

	suspend fun isSetupCompleteAsync(): Boolean = !isSetupUnfinished && withContext(ioDispatcher) { checkToolsIsInstalled() }

	private fun checkToolsIsInstalled(): Boolean =
		IJdkDistributionProvider.getInstance().installedDistributions.isNotEmpty() &&
			Environment.ANDROID_HOME.exists() &&
			!SetupMarker.exists()

	/**
	 * Checks the app's internal storage and returns detailed information.
	 */
	private fun getStorageInfo(context: Context): StorageInfo {
		val internalStoragePath = context.filesDir.path
		val stat = StatFs(internalStoragePath)

		val availableStorageInBytes = stat.availableBlocksLong * stat.blockSizeLong
		val requiredStorageInBytes = getMinimumStorageNeeded().gigabytesToBytes()

		val isLowStorage = availableStorageInBytes < requiredStorageInBytes

		val additionalBytesNeeded =
			(requiredStorageInBytes - availableStorageInBytes)
				.coerceAtLeast(0L)

		return StorageInfo(isLowStorage, availableStorageInBytes, additionalBytesNeeded)
	}

	suspend fun checkStorageAndNotify(context: Context): Boolean {
		val message = lowStorageMessage(context) ?: return true
		_events.emit(InstallationEvent.ShowError(message))
		return false
	}

	/** What to tell the user if there is too little free storage for setup, or null if there is enough. */
	@VisibleForTesting
	internal suspend fun lowStorageMessage(context: Context): String? =
		withContext(ioDispatcher) {
			val storageInfo = getStorageInfo(context)
			if (!storageInfo.isLowStorage) {
				return@withContext null
			}

			context.getString(
				R.string.not_enough_storage,
				storageInfo.additionalBytesNeeded.bytesToGigabytes(),
				storageInfo.availableBytes.bytesToGigabytes(),
			)
		}
}

/** Without the plugin system (not initialized yet) there is nothing to start; the files stay for the next start. */
private suspend fun startBundledPluginsWithManager(context: Context) {
	val manager = PluginManager.getInstance() ?: return
	BundledPluginStartup(
		record = BundledAddonsRecord.inFilesDir(context.filesDir),
		// Recorded as the start-up's list is, so dismissing a failure once covers the next start too,
		// and under the load lock, so another load can't change the list it reads (ADFA-7383).
		reloadPlugins = { manager.loadPlugins { recordLoadFailures(context, manager) } },
		reason = ::addonFailureReason,
	).start()
}
