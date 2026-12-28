package org.appdevforall.codeonthego.assets.addons

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** Where start-up is in applying the build's bundle ([BundleSyncAtStart.state]). */
enum class BundleSyncState {
	/** The plugin system has not started yet; the screen in front waits, up to a limit. */
	NOT_STARTED,

	/** Comparing the build's bundle with the record. */
	CHECKING,

	/** Installing the build's bundle. */
	SYNCING,

	/** The check or sync is over; plugins are loading and their failures are being recorded. */
	LOADING,

	/** Start-up is over, or the plugin system will not start. */
	IDLE,
}

/** The state once plugins start to load: a check or sync still under way is over. */
internal fun BundleSyncState.afterSync(): BundleSyncState =
	if (this == BundleSyncState.CHECKING || this == BundleSyncState.SYNCING) BundleSyncState.LOADING else this

/**
 * The start-up's way through [BundleSyncState], behind [BundleSyncAtStart], which adds the Android
 * side. Kept free of Android so the order of states is tested on the JVM.
 */
internal class StartupSync {
	private val mutableState = MutableStateFlow(BundleSyncState.NOT_STARTED)
	val state: StateFlow<BundleSyncState> = mutableState.asStateFlow()

	fun begin() {
		mutableState.value = BundleSyncState.CHECKING
	}

	/** A sync is installing files: the screen in front shows its progress bar. */
	fun syncing() {
		mutableState.value = BundleSyncState.SYNCING
	}

	fun loading() {
		mutableState.update { it.afterSync() }
	}

	fun end() {
		mutableState.value = BundleSyncState.IDLE
	}

	/**
	 * Runs [sync], true when it synced. Never throws but for cancellation: an error goes to [onError]
	 * and counts as no sync. Leaves [state] at [BundleSyncState.CHECKING], or [BundleSyncState.SYNCING]
	 * after a sync, even on an error: plugins have yet to load, and the screen in front waits for that
	 * load's failures, so only [loading] and then [end] move on (ADFA-7383).
	 */
	fun run(
		sync: () -> Boolean,
		onError: (Exception) -> Unit,
	): Boolean =
		try {
			sync()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			onError(e)
			false
		}
}

/**
 * What the screen in front waits for before it reads the add-on failures. [showProgress] runs
 * while a sync installs files, and [hideProgress] when it ends. Loading the plugins can hang in a
 * plugin's own start-up, so that wait stops after [loadTimeoutMs] and the failures recorded so far
 * are read. While loading hangs, none of its failures are among them: they are recorded only once
 * loading returns, and until it does, every call waits [loadTimeoutMs] again. A plugin system that
 * has not started after [startTimeoutMs] is not waited for at all.
 */
suspend fun awaitBundleSync(
	state: StateFlow<BundleSyncState>,
	startTimeoutMs: Long,
	loadTimeoutMs: Long,
	showProgress: suspend () -> Unit,
	hideProgress: suspend () -> Unit,
) {
	val started =
		withTimeoutOrNull(startTimeoutMs) {
			state.first { it != BundleSyncState.NOT_STARTED && it != BundleSyncState.CHECKING }
		} ?: return
	if (started == BundleSyncState.IDLE) return
	if (started == BundleSyncState.SYNCING) {
		showProgress()
		try {
			state.first { it != BundleSyncState.SYNCING }
		} finally {
			hideProgress()
		}
	}
	withTimeoutOrNull(loadTimeoutMs) { state.first { it == BundleSyncState.IDLE } }
}
