package org.appdevforall.codeonthego.assets.addons

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Where start-up is in applying the build's bundle ([BundleSyncAtStart.state]). */
enum class BundleSyncState {
	/** The plugin system has not started yet; the main screen waits, up to a limit. */
	NOT_STARTED,

	/** Comparing the build's bundle with the record. */
	CHECKING,

	/** Installing the build's bundle. */
	SYNCING,

	/** The sync is over; plugins are loading and the bundled ones' failures are being recorded. */
	LOADING,

	/** Start-up is over, or the plugin system will not start. */
	IDLE,
}

/**
 * What the main screen waits for before it reads the bundled add-ons' failures. [showProgress] runs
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
