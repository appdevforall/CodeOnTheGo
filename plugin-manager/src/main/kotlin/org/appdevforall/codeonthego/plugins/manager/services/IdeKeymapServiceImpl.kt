package org.appdevforall.codeonthego.plugins.manager.services

import android.os.Looper
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.services.IdeKeymapService
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.KeymapWriteResult
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import java.util.Collections
import java.util.EnumSet

/**
 * The IDE's keymap as plugins see it. The app installs one with
 * [org.appdevforall.codeonthego.plugins.manager.core.PluginManager.installKeymapSource]; this module
 * cannot reach the keymap, which lives in the app module.
 */
interface KeymapSource {
	/** See [IdeKeymapService.getBindableTargets]. */
	fun bindableTargets(): List<KeymapTarget>

	/** See [IdeKeymapService.getDefaultBindings]. */
	fun defaultBindings(): List<KeymapBinding>

	/** See [IdeKeymapService.getUserKeymap]. */
	fun userKeymap(): UserKeymap

	/** See [IdeKeymapService.writeUserEntries]. */
	fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult
}

/**
 * The [IdeKeymapService] the plugin manager registers for each plugin, with that plugin's permissions.
 *
 * As with [DebuggerEndpointServiceImpl], the permission check declares intent: plugins share Code on
 * the Go's process and can reach host objects by reflection. This service keeps its own unmodifiable
 * copy of the permissions, so changing the set it was built from grants nothing.
 */
internal class IdeKeymapServiceImpl(
	private val pluginId: String,
	permissions: Set<PluginPermission>,
	/** Null when the app could not install one; every call then fails rather than report an empty keymap. */
	private val sourceProvider: () -> KeymapSource?,
	private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
) : IdeKeymapService {
	private val permissions: Set<PluginPermission> =
		Collections.unmodifiableSet(EnumSet.noneOf(PluginPermission::class.java).apply { addAll(permissions) })

	override fun getBindableTargets(): List<KeymapTarget> = source("getBindableTargets").bindableTargets()

	override fun getDefaultBindings(): List<KeymapBinding> = source("getDefaultBindings").defaultBindings()

	override fun getUserKeymap(): UserKeymap = source("getUserKeymap").userKeymap()

	override fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult {
		if (PluginPermission.KEYMAP_WRITE !in permissions) {
			throw SecurityException(
				"Plugin $pluginId does not have required permissions: ${PluginPermission.KEYMAP_WRITE.name}",
			)
		}
		// A copy, so a list the plugin changes while the write runs cannot alter what is saved.
		return source("writeUserEntries").writeUserEntries(entries.toList())
	}

	private fun source(method: String): KeymapSource {
		check(!isMainThread()) { "IdeKeymapService.$method() may read files; call it off the main thread" }
		return sourceProvider()
			?: throw IllegalStateException(
				"The keymap is unavailable: Code on the Go could not set up access to it when it started",
			)
	}
}
