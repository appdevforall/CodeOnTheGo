
package org.appdevforall.codeonthego.plugins

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

interface IPlugin {
	fun initialize(context: PluginContext): Boolean

	fun activate(): Boolean

	fun deactivate(): Boolean

	fun dispose()
}

/**
 * Identity and provenance of an installed plugin, as the host read them out of the `.cgp`.
 *
 * Every field is derived by the IDE from the plugin's manifest; a plugin does not state its own
 * metadata at runtime. [vcsRevision] and [buildTimestamp] are null for a plugin built before
 * provenance existed, so null means "this build predates provenance" rather than "built from
 * nothing" -- a caller that renders them should omit the field instead of showing it empty.
 */
@Parcelize
data class PluginMetadata
	@JvmOverloads
	constructor(
		val id: String,
		val name: String,
		val version: String,
		val description: String,
		val author: String,
		val minIdeVersion: String,
		val permissions: List<String> = emptyList(),
		val dependencies: List<String> = emptyList(),
		val iconDayPath: String? = null,
		val iconNightPath: String? = null,
		/** Commit the plugin was built from, or null for a plugin built before provenance existed. */
		val vcsRevision: String? = null,
		/** `yyyyMMddHHmmss` UTC build stamp, commit-derived where the build could reach git. */
		val buildTimestamp: String? = null,
	) : Parcelable

enum class PluginPermission(
	val key: String,
	val description: String,
) {
	FILESYSTEM_READ("filesystem.read", "Read files from project directory"),
	FILESYSTEM_WRITE("filesystem.write", "Write files to project directory"),
	NETWORK_ACCESS("network.access", "Access network resources"),
	SYSTEM_COMMANDS("system.commands", "Execute system commands"),
	IDE_SETTINGS("ide.settings", "Modify IDE settings"),
	PROJECT_STRUCTURE("project.structure", "Modify project structure"),
	NATIVE_CODE("native.code", "Execute native machine code"),
	IDE_ENVIRONMENT_WRITE(
		"ide.environment.write",
		"Write to IDE-managed directories such as the Android SDK, NDK, offline libraries, and cache",
	),
	DEBUGGER_ENDPOINTS(
		"debugger.endpoints",
		"Read the port and token of the open project's SQLite debugger servers. The token lets the plugin query and " +
			"change the databases of the project's apps. Also render the project's SQL templates and read the Room " +
			"schemas it exports (SqlTemplateService). Plugins run in " +
			"Code on the Go's process, so this declares intent and cannot stop reflection",
	),
	KEYMAP_WRITE("keymap.write", "Change the IDE's keyboard shortcuts"),
}

data class PluginInfo(
	val metadata: PluginMetadata,
	val isEnabled: Boolean,
	val isLoaded: Boolean,
	val loadError: String? = null,
)
