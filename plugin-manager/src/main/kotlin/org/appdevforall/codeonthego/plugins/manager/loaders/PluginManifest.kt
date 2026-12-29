package org.appdevforall.codeonthego.plugins.manager.loaders

import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import org.appdevforall.codeonthego.plugins.PluginMetadata
import java.io.File
import java.io.InputStreamReader
import java.util.jar.JarFile

data class PluginManifest(
	@SerializedName("id")
	val id: String,
	@SerializedName("name")
	val name: String,
	@SerializedName("version")
	val version: String,
	@SerializedName("description")
	val description: String,
	@SerializedName("author")
	val author: String,
	@SerializedName("main_class")
	val mainClass: String,
	@SerializedName("min_ide_version")
	val minIdeVersion: String,
	@SerializedName("max_ide_version")
	val maxIdeVersion: String? = null,
	@SerializedName("permissions")
	val permissions: List<String> = emptyList(),
	@SerializedName("dependencies")
	val dependencies: List<String> = emptyList(),
	@SerializedName("extensions")
	val extensions: List<ExtensionInfo> = emptyList(),
	@SerializedName("sidebar_items")
	val sidebarItems: Int = 0,
	@SerializedName("build_actions")
	val buildActions: List<ManifestBuildAction> = emptyList(),
	@SerializedName("icon_day")
	val iconDay: String? = null,
	@SerializedName("icon_night")
	val iconNight: String? = null,
	@SerializedName("vcs_revision")
	val vcsRevision: String? = null,
	@SerializedName("build_timestamp")
	val buildTimestamp: String? = null,
)

data class ExtensionInfo(
	@SerializedName("type")
	val type: String,
	@SerializedName("class")
	val className: String,
	@SerializedName("priority")
	val priority: Int = 0,
)

data class ManifestBuildAction(
	@SerializedName("id")
	val id: String,
	@SerializedName("name")
	val name: String,
	@SerializedName("description")
	val description: String = "",
	@SerializedName("category")
	val category: String = "CUSTOM",
	@SerializedName("command")
	val command: String? = null,
	@SerializedName("arguments")
	val arguments: List<String> = emptyList(),
	@SerializedName("gradle_task")
	val gradleTask: String? = null,
	@SerializedName("working_directory")
	val workingDirectory: String? = null,
	@SerializedName("environment")
	val environment: Map<String, String> = emptyMap(),
	@SerializedName("timeout_ms")
	val timeoutMs: Long = 600_000,
)

/**
 * Absent and blank state the same thing -- the `.cgp` carries no revision -- so both become null.
 * A blank value would reach the plugin details dialog as an empty "Built From" row, which reads as
 * "built from nothing" rather than "this build predates provenance".
 */
internal fun normalizeProvenanceValue(raw: String?): String? = raw?.takeIf { it.isNotBlank() }

fun PluginManifest.toPluginMetadata() =
	PluginMetadata(
		id = id,
		name = name,
		version = version,
		description = description,
		author = author,
		minIdeVersion = minIdeVersion,
		dependencies = dependencies,
		permissions = permissions,
		vcsRevision = vcsRevision,
		buildTimestamp = buildTimestamp,
	)

object PluginManifestParser {
	private const val TAG = "PluginManifestParser"
	private val gson = Gson()

	fun parseFromJar(jarFile: File): PluginManifest? {
		return try {
			JarFile(jarFile).use { jar ->
				val entry =
					jar.getJarEntry("plugin.json")
						?: jar.getJarEntry("META-INF/plugin.json")
						?: return null

				val inputStream = jar.getInputStream(entry)
				val reader = InputStreamReader(inputStream)
				gson.fromJson(reader, PluginManifest::class.java)?.normalize()
			}
		} catch (e: Exception) {
			Log.w(TAG, "Failed to parse plugin.json: [${e.javaClass.simpleName}] ${e.message}", e)
			null
		}
	}

	fun parseFromString(json: String): PluginManifest? =
		try {
			gson.fromJson(json, PluginManifest::class.java)?.normalize()
		} catch (e: Exception) {
			Log.w(TAG, "Failed to parse plugin manifest JSON: [${e.javaClass.simpleName}] ${e.message}", e)
			null
		}

	fun toJson(manifest: PluginManifest): String = gson.toJson(manifest)

	// Gson ignores Kotlin nullability and the defaults, so a manifest missing a list leaves it null
	// here despite the non-null type. Hence the null checks and orEmpty() calls below.
	@Suppress("SENSELESS_COMPARISON")
	private fun PluginManifest.normalize(): PluginManifest {
		val normalizedActions = buildActions.orEmpty().map { it.normalize() }
		val normalizedRevision = normalizeProvenanceValue(vcsRevision)
		val normalizedTimestamp = normalizeProvenanceValue(buildTimestamp)
		return if (
			permissions == null || dependencies == null || extensions == null || buildActions == null ||
			normalizedActions !== buildActions ||
			normalizedRevision !== vcsRevision || normalizedTimestamp !== buildTimestamp
		) {
			copy(
				permissions = permissions.orEmpty(),
				dependencies = dependencies.orEmpty(),
				extensions = extensions.orEmpty(),
				buildActions = normalizedActions,
				vcsRevision = normalizedRevision,
				buildTimestamp = normalizedTimestamp,
			)
		} else {
			this
		}
	}

	@Suppress("SENSELESS_COMPARISON")
	private fun ManifestBuildAction.normalize(): ManifestBuildAction {
		if (arguments == null || environment == null || timeoutMs == 0L) {
			return copy(
				arguments = arguments.orEmpty(),
				environment = environment.orEmpty(),
				timeoutMs = if (timeoutMs == 0L) 600_000 else timeoutMs,
			)
		}
		return this
	}
}
