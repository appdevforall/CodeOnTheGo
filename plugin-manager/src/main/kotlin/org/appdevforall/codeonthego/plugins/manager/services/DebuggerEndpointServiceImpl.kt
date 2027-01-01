package org.appdevforall.codeonthego.plugins.manager.services

import android.os.Looper
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpoint
import org.appdevforall.codeonthego.plugins.services.DebuggerEndpointService
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Collections
import java.util.EnumSet
import java.util.concurrent.CancellationException

/**
 * Where the host keeps what apps reported: the app module's `debugger_endpoint_table`. The app
 * installs one with [org.appdevforall.codeonthego.plugins.manager.core.PluginManager.installDebuggerEndpointSource];
 * this module cannot reach the table itself.
 */
fun interface DebuggerEndpointSource {
	/** Returns the endpoints stored for the project at [projectLocation], as it appears in `recent_project_table.location`: its canonical path. */
	fun endpointsFor(projectLocation: String): List<DebuggerEndpoint>

	/** Lets go of the apps that [endpointsFor] keeps awake (ADFA-7225). Must not block: it can run on the main thread. */
	fun letGoOfApps() = Unit
}

/**
 * The [DebuggerEndpointService] the plugin manager registers for each plugin, with that plugin's permissions.
 *
 * Plugins run in Code on the Go's process, and their class loader's parent is the host's, so the
 * permission check declares intent: it cannot stop a plugin that reaches host objects by reflection.
 * It does not stop a plugin without the permission from reaching another plugin's service either:
 * two public entry points hand it out, `PluginManager.getInstance().getLoadedPlugin(id).context.services`
 * and `PluginFragmentHelper.getServiceRegistry`. Both are tracked in ADFA-7194. What this class does
 * keep: the source is held privately by the plugin manager, which installs it once, and this service
 * keeps its own unmodifiable copy of the permissions, so changing the set it was built from grants nothing.
 */
internal class DebuggerEndpointServiceImpl(
	private val pluginId: String,
	permissions: Set<PluginPermission>,
	private val projectRootProvider: () -> File?,
	/** Null when the app could not install one; [getEndpoints] then fails rather than report no apps. */
	private val sourceProvider: () -> DebuggerEndpointSource?,
	private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
	/** False for a plugin saved as disabled: it stays closed through its own initialize() until [reopen]. */
	startOpen: Boolean = true,
) : DebuggerEndpointService {
	private val permissions: Set<PluginPermission> =
		Collections.unmodifiableSet(EnumSet.noneOf(PluginPermission::class.java).apply { addAll(permissions) })

	// Set by close, cleared by reopen. A disabled plugin keeps its services, and any thread it left running.
	@Volatile
	private var closed = !startOpen

	@Throws(InterruptedException::class)
	override fun getEndpoints(): List<DebuggerEndpoint> {
		if (PluginPermission.DEBUGGER_ENDPOINTS !in permissions) {
			throw SecurityException(
				"Plugin $pluginId does not have required permissions: ${PluginPermission.DEBUGGER_ENDPOINTS.name}",
			)
		}
		requireOpen()

		check(!isMainThread()) { "DebuggerEndpointService.getEndpoints() reads a database; call it off the main thread" }

		val source =
			sourceProvider()
				?: throw IllegalStateException(
					"The SQLite debugger endpoints are unavailable: Code on the Go could not set up access to them when it started",
				)
		val root = projectRootProvider() ?: return emptyList()
		// The canonical path, as recent_project_table.location holds it, falling back to the absolute
		// path as the app's pairing does, so a project opened through a symlink still finds its apps.
		// Only an Exception falls back: a VirtualMachineError propagates.
		val location =
			try {
				root.canonicalPath
			} catch (e: Exception) {
				root.absolutePath
			}
		val endpoints =
			try {
				source.endpointsFor(location)
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				throw e
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				log.warn("getEndpoints failed for plugin {}", pluginId, e)
				throw IllegalStateException("Could not read the SQLite debugger endpoints: ${e.message}", e)
			}
		// A disable, or a close or change of the project, during the read came too early for the apps that this read keeps awake.
		if (closed || projectRootProvider() != root) letGoOfApps()
		// Again after the read: a plugin disabled while it ran gets no tokens either.
		requireOpen()
		// The contract promises an unmodifiable list, whatever list the source built.
		return Collections.unmodifiableList(ArrayList(endpoints))
	}

	/**
	 * Refuses every later call, and one still reading, with [CancellationException] until [reopen],
	 * as [IdeTerminalServiceImpl.cancelAll] does. Called when the plugin is disabled or unloaded.
	 * Also lets go of the apps kept awake; another plugin that uses them holds them again with its next call.
	 */
	fun close() {
		closed = true
		letGoOfApps()
	}

	/** Lets calls through again after [close]. Called when the plugin is enabled. */
	fun reopen() {
		closed = false
	}

	private fun letGoOfApps() {
		if (PluginPermission.DEBUGGER_ENDPOINTS !in permissions) return
		// A disable or an unload must go on whatever happens here; the hold also ends by itself.
		runCatching { sourceProvider()?.letGoOfApps() }
			.onFailure { log.warn("Letting go of the apps failed for plugin {}", pluginId, it) }
	}

	private fun requireOpen() {
		if (closed) throw CancellationException("Plugin $pluginId is disabled or unloaded")
	}

	private companion object {
		private val log = LoggerFactory.getLogger(DebuggerEndpointServiceImpl::class.java)
	}
}
