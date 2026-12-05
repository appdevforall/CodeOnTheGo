package com.itsaky.androidide.assets.addons

import android.content.Context
import com.itsaky.androidide.plugins.manager.core.PluginManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException

private val logger = LoggerFactory.getLogger("PluginLoadFailures")

/**
 * Records the plugins that failed in [manager]'s last load, for the main screen's error bar
 * ([PluginLoadFailureRecord]). A record that can't be written is logged: the failures then go
 * unreported, and the plugins are unaffected.
 */
internal suspend fun recordLoadFailures(
	context: Context,
	manager: PluginManager,
) = withContext(Dispatchers.IO) {
	try {
		PluginLoadFailureRecord.inFilesDir(context.filesDir).update(manager.getLoadFailures())
	} catch (e: IOException) {
		logger.warn("Could not record the plugins that failed to load", e)
	}
}
