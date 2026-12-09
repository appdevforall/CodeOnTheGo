package com.itsaky.androidide.assets.addons

import android.content.Context
import com.itsaky.androidide.plugins.manager.core.PluginManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("PluginLoadFailures")

/**
 * Records the plugins that failed in [manager]'s last load, for the main screen's error bar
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
