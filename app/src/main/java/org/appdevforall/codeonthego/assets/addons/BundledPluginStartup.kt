package org.appdevforall.codeonthego.assets.addons

import kotlin.coroutines.cancellation.CancellationException

/**
 * Starts the plugins a first installation copied from the bundle. A reload that fails is recorded
 * against every bundled plugin, for the screen in front to report once ([BundledAddonsRecord.markReported]);
 * the failures of a reload that finishes go to [PluginLoadFailureRecord] (ADFA-7383).
 *
 * A failure here never fails the setup: [start] returns normally whatever the plugins do.
 */
class BundledPluginStartup(
	private val record: BundledAddonsRecord,
	private val reloadPlugins: suspend () -> Unit,
	/** What is recorded for a reload that failed ([org.appdevforall.codeonthego.plugins.manager.core.addonFailureReason]). */
	private val reason: (Exception) -> String,
) {
	/**
	 * True only when the reload finished, so its failures can be read. With nothing to start there was
	 * no reload: the plugin manager's list may still be filling from the start-up load, which records
	 * its own list when it finishes.
	 */
	suspend fun start(): Boolean {
		val pluginIds = record.read()?.pluginIds.orEmpty()
		// A thin build copied no plugin, so there is nothing to start.
		if (pluginIds.isEmpty()) return false

		val reloadFailure =
			try {
				reloadPlugins()
				return true
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				reason(e)
			}
		record.recordFailures(pluginIds.associateWith { reloadFailure })
		return false
	}
}
