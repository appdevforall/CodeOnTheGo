package org.appdevforall.codeonthego.assets.addons

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.plugins.manager.core.addonFailureText
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.utils.flashErrorTracked
import org.appdevforall.codeonthego.utils.flashProgress

/** How long a screen waits for the plugin system to begin its bundle check. */
private const val BUNDLE_SYNC_START_TIMEOUT_MS = 30_000L

// Loading plugins after a sync can hang in a plugin's own start-up; the failures recorded by then
// are reported anyway.
private const val BUNDLE_LOAD_TIMEOUT_MS = 60_000L

/**
 * Tells the user once which plugins did not load at start-up, bundled or not (ADFA-7383), and which
 * bundled add-ons could not be installed. Call once, from onCreate.
 *
 * The report runs while this screen is in front. When another screen covers it, the bar goes and the
 * failures stay unreported, so the screen on top reports them instead: with "Open last project" on,
 * the editor opens over the main screen at start-up, and a bar left on the main screen went unseen
 * (device check). The failures are marked reported only when the user taps the bar's Dismiss button
 * ([reportFailures]); a screen that goes away first, as a font scale change recreates it, shows them
 * again next time.
 *
 * Waits for the start-up first, showing a progress bar while it installs a new bundle (ADFA-7239), so
 * the failures of this start's load are recorded before they are read.
 */
fun <T> T.reportAddonFailuresWhileInFront() where T : Activity, T : LifecycleOwner {
	lifecycleScope.launch {
		repeatOnLifecycle(Lifecycle.State.RESUMED) {
			awaitStartup()
			// inFilesDir resolves a canonical path, a disk read that stays off the main thread.
			val logs = withContext(Dispatchers.IO) { addonFailureLogs(filesDir) }
			logs.reportFailures { failures ->
				flashErrorTracked(
					getString(
						string.msg_addons_failed,
						boundedFailureList(failures.map { "${it.pluginId}: ${addonFailureText(it.message)}" }) {
							resources.getQuantityString(R.plurals.msg_addons_failed_more, it, it)
						},
					),
				)
			}
		}
	}
}

private suspend fun Activity.awaitStartup() {
	// The screen can resume before the plugin system starts. If it never does (a failed start-up that
	// is retried later), stop waiting and report what is recorded.
	var bar: Flashbar? = null
	awaitBundleSync(
		state = BundleSyncAtStart.state,
		startTimeoutMs = BUNDLE_SYNC_START_TIMEOUT_MS,
		loadTimeoutMs = BUNDLE_LOAD_TIMEOUT_MS,
		showProgress = { bar = flashProgress { message(getString(string.msg_updating_bundled_addons)) } },
		hideProgress = { withContext(NonCancellable + Dispatchers.Main) { bar?.dismiss() } },
	)
}
