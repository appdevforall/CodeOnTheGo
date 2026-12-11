package org.appdevforall.codeonthego.plugins.manager.services

import android.content.Context
import android.view.View
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.pluginCategory
import org.appdevforall.codeonthego.plugins.manager.pluginReadableCategory
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService

/**
 * Implementation of the tooltip service for plugins.
 * Delegates to the main TooltipManager, using "plugin_<pluginId>" as the category
 * so plugin entries are stored alongside built-in documentation in documentation.db
 * without conflicting with them. A plugin may also read the IDE's own categories
 * (ide, java, kotlin, xml), but never another plugin's.
 */
class IdeTooltipServiceImpl(
	private val context: Context,
	private val pluginId: String,
	private val activityProvider: PluginManager.ActivityProvider?,
) : IdeTooltipService {
	private val pluginCategory = pluginCategory(pluginId)

	/**
	 * Returns a context suitable for inflating the tooltip layout.
	 * Prefers the live Activity (correct Material3 theme + dark mode configuration).
	 * Falls back to the app context.
	 */
	private fun resolvedContext(): Context {
		activityProvider?.getCurrentActivity()?.let { activity ->
			if (!activity.isFinishing && !activity.isDestroyed) return activity
		}
		return context
	}

	override fun showTooltip(
		anchorView: View,
		category: String,
		tag: String,
	) {
		val readable = pluginReadableCategory(pluginId, category)
		try {
			TooltipManager.showTooltip(resolvedContext(), anchorView, readable, tag)
		} catch (e: android.view.InflateException) {
			android.util.Log.e("IdeTooltipService", "Failed to inflate tooltip layout: $readable.$tag", e)
		} catch (e: Exception) {
			android.util.Log.e("IdeTooltipService", "Failed to show tooltip: $readable.$tag", e)
		}
	}

	override fun showTooltip(
		anchorView: View,
		tag: String,
	) {
		try {
			TooltipManager.showTooltip(resolvedContext(), anchorView, pluginCategory, tag)
		} catch (e: Exception) {
			android.util.Log.e("IdeTooltipService", "Failed to show tooltip: $pluginCategory.$tag", e)
		}
	}
}
