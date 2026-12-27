package org.appdevforall.codeonthego.assets.addons

import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import java.io.File
import java.io.IOException

/**
 * Applies the build's bundle to an installation that already has one (ADFA-7239): after an update
 * to an APK with another bundle, or after a first installation that stopped before its record was
 * written.
 *
 * The new bundle replaces the recorded one. Every bundled add-on is installed, overwriting a user's
 * plugin with the same ID if it is signed with the same key (one signed with another key stays, and
 * the bundled plugin is reported instead) and a user's template with the same name, and bringing back
 * one the user removed. A recorded add-on the new bundle lacks is removed, so a thin APK removes them all. Other
 * user add-ons are left alone. One that can't be removed fails the sync. One that is not removed
 * because of a rejected copy stays in the record and installed until a later bundle syncs; the
 * same bundle does not sync again, since its fingerprint is now the recorded one.
 *
 * A bundled plugin whose build is already the only one installed for its ID is copied over in
 * place and keeps its state (enabled or not, crash count); only a real change of build goes
 * through [uninstallPlugin], which clears that state, as an install from the Add-ons Manager does.
 * Either way the plugin's data folder stays: it holds what the user saved, such as JVM-Tools' run
 * configurations. A plugin the new bundle drops is removed with its data.
 *
 * The record is written last, so a sync cut short runs again at the next start.
 *
 * @param readPluginId the plugin ID in a plugin file's manifest, or null.
 * @param signatureOf the signing certificate hash of a plugin file, or null if it can't be read.
 * @param uninstallPlugin removes every installed file of a plugin ID, with its state, and with its data
 *   folder unless keepData.
 */
class BundleSync(
	private val record: BundledAddonsRecord,
	private val pluginsDir: File,
	private val templatesDir: File,
	private val readPluginId: (File) -> String?,
	private val signatureOf: (File) -> ByteArray?,
	private val uninstallPlugin: (pluginId: String, keepData: Boolean) -> Unit,
) {
	/**
	 * The installer removes another build of a bundled ID when the old bundle installed that ID, or when the
	 * signature rule allows it; uninstalling clears that plugin's state too, but keeps its data folder. An
	 * unchanged build lands in place and is not uninstalled.
	 */
	private fun installer(bundledBefore: Set<String>) =
		BundledAddonInstaller(pluginsDir, templatesDir, readPluginId, signatureOf, bundledBefore) { pluginId, _ ->
			uninstallPlugin(pluginId, true)
		}

	/** True when [entries] are not the recorded bundle, or no bundle is recorded. */
	fun isNeeded(entries: List<BundledEntry>): Boolean = record.read()?.fingerprint != BundledAddons.fingerprint(entries)

	/**
	 * Installs [entries] from [source] in place of the recorded bundle, and records them. An I/O
	 * error propagates and leaves the old record, so the sync runs again.
	 */
	fun sync(
		source: BundleSource,
		entries: List<BundledEntry>,
	): BundledAddonsState {
		val old = record.read()
		val installer = installer(old?.pluginIds.orEmpty().toSet())

		val installed =
			entries.map { entry ->
				source.open(entry.kind.dir, entry.fileName).use { installer.install(entry.kind, entry.fileName, it, entry.sha256) }
			}

		val pluginIds = installed.mapNotNull { it.pluginId }.toSet()
		val templateFiles = installed.filter { it.kind == BundledAddonKind.TEMPLATE }.mapNotNull { it.file?.name }.toSet()

		val rejected = installed.filter { it.failure != null }
		val droppedPlugins = old?.pluginIds.orEmpty().filterNot { it in pluginIds }
		val droppedTemplates = old?.templateFiles.orEmpty().filterNot { it in templateFiles }

		// A plugin rejected before its ID was read may be a recorded one the new bundle still has, and
		// removing by the old record would then delete its working build. Its dropped IDs stay recorded
		// instead, so the first sync of a later bundle without such a rejection removes them. The same
		// bundle does not sync again, so until then they stay installed.
		val keptPlugins =
			if (rejected.any { it.kind == BundledAddonKind.PLUGIN && it.rejectedPluginId == null }) {
				droppedPlugins
			} else {
				droppedPlugins.filter { id -> rejected.any { it.rejectedPluginId == id } }
			}
		// A rejected template is known by name, and only its own installed copy is kept.
		val keptTemplates =
			droppedTemplates.filter { name ->
				rejected.any { it.kind == BundledAddonKind.TEMPLATE && it.sourceName == name }
			}

		(droppedPlugins - keptPlugins.toSet()).forEach(::removePlugin)
		(droppedTemplates - keptTemplates.toSet()).forEach(::removeTemplate)

		val state =
			BundledAddonsState(
				fingerprint = BundledAddons.fingerprint(entries),
				pluginIds = (pluginIds + keptPlugins).sorted(),
				templateFiles = (templateFiles + keptTemplates).sorted(),
				// The old bundle's failures went with it; these are the new one's rejected copies.
				failures =
					installed
						.mapNotNull { addon -> addon.failure?.let { BundledPluginFailure(addon.sourceName ?: "?", it) } }
						.sortedBy { it.pluginId },
			)
		record.write(state)
		return state
	}

	/** Uninstalls a plugin the new bundle drops. Throws if a build stays, so the sync runs again. */
	private fun removePlugin(pluginId: String) {
		uninstallPlugin(pluginId, false)
		// listFiles() is null both for a missing folder, which holds no build, and for an I/O error.
		val files =
			pluginsDir.listFiles()
				?: if (pluginsDir.exists()) throw IOException("Could not list $pluginsDir to check that $pluginId was removed") else return
		val left =
			files.filter { file ->
				file.isFile &&
					file.name.endsWith(".$PLUGIN_ARCHIVE_EXTENSION", ignoreCase = true) &&
					runCatching { readPluginId(file) }.getOrNull() == pluginId
			}
		if (left.isNotEmpty()) {
			throw IOException("Could not remove $pluginId, which the new bundle drops: ${left.joinToString { it.name }}")
		}
	}

	/** Deletes a template the new bundle drops. Throws if it stays, so the sync runs again. */
	private fun removeTemplate(name: String) {
		val file = File(templatesDir, name).takeIf { it.parentFile == templatesDir } ?: return
		if (!file.delete() && file.exists()) {
			throw IOException("Could not remove the template $name, which the new bundle drops")
		}
	}
}
