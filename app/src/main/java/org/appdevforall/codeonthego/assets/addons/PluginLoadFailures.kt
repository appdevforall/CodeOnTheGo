package org.appdevforall.codeonthego.assets.addons

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("PluginLoadFailures")

/**
 * Records the plugins that failed in [manager]'s last load, for the error bar
 * ([PluginLoadFailureRecord.recordLoad]). Call only after a load that finished. A record that can't be
 * written is logged: the failures then go unreported, and the plugins are unaffected.
 */
internal suspend fun recordLoadFailures(
	context: Context,
	manager: PluginManager,
) = withContext(Dispatchers.IO) {
	PluginLoadFailureRecord.recordLoad(context.filesDir, manager::getLoadFailures)?.let {
		logger.warn("Could not record the plugins that failed to load", it)
	}
}

/**
 * Drops [pluginId] from the plugins that failed to load, once it is no longer installed: uninstalled, or
 * its install removed the old build and then failed. A record that can't be written is logged: the bar
 * may then name the plugin until the next start.
 */
internal fun forgetLoadFailure(
	context: Context,
	pluginId: String,
) {
	try {
		PluginLoadFailureRecord.inFilesDir(context.filesDir).forget(pluginId)
	} catch (e: Exception) {
		logger.warn("Could not drop {} from the plugins that failed to load", pluginId, e)
	}
}
