package org.appdevforall.codeonthego.assets.addons

import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A bundled plugin that did not load, and whether the user has been told. */
data class BundledPluginFailure(
	val pluginId: String,
	val message: String,
	val reported: Boolean = false,
)

/** What the first installation took from the build's bundle. */
data class BundledAddonsState(
	/** [BundledAddons.fingerprint] of the bundle that was installed. */
	val fingerprint: String,
	val pluginIds: List<String> = emptyList(),
	val templateFiles: List<String> = emptyList(),
	val failures: List<BundledPluginFailure> = emptyList(),
)

/**
 * The record of an installed bundle: which plugins and templates came from the build, and which
 * bundled plugins failed to load. Kept in a properties file, as `plugin_crash_counts.properties` is.
 *
 * [write] runs only after every bundle file is in place, so a record exists only for a complete
 * install, and replaces the file in one step. A missing or unreadable file reads as no record.
 * The installation writes it for a thin build too, with an empty bundle.
 */
class BundledAddonsRecord(
	private val file: File,
) : FailureLog {
	@Synchronized
	fun read(): BundledAddonsState? {
		if (!file.isFile) return null
		return try {
			val props = Properties()
			file.inputStream().use { props.load(it) }
			val fingerprint = props.getProperty(FINGERPRINT) ?: return null
			BundledAddonsState(
				fingerprint = fingerprint,
				pluginIds = props.indexed(PLUGIN),
				templateFiles = props.indexed(TEMPLATE),
				failures = props.failures(),
			)
		} catch (e: IOException) {
			logger.warn("Could not read {}", file, e)
			null
		} catch (e: IllegalArgumentException) {
			// Properties.load on a malformed escape.
			logger.warn("Could not read {}", file, e)
			null
		}
	}

	/** Replaces the record with [state]; failures it carries are kept as given. */
	@Synchronized
	fun write(state: BundledAddonsState) {
		val props = Properties()
		props.setProperty(FINGERPRINT, state.fingerprint)
		state.pluginIds.forEachIndexed { n, id -> props.setProperty("$PLUGIN.$n", id) }
		state.templateFiles.forEachIndexed { n, name -> props.setProperty("$TEMPLATE.$n", name) }
		state.failures.forEachIndexed { n, failure ->
			props.setProperty("$FAILURE.$n.id", failure.pluginId)
			props.setProperty("$FAILURE.$n.message", failure.message)
			props.setProperty("$FAILURE.$n.reported", failure.reported.toString())
		}

		file.parentFile?.mkdirs()
		val temp = File(file.parentFile, ".${file.name}.${UUID.randomUUID()}.tmp")
		try {
			temp.outputStream().use { props.store(it, null) }
			AtomicFiles.moveInto(temp, file)
		} finally {
			temp.delete()
		}
	}

	/**
	 * Stores [failures] (plugin ID to message) as unreported. A failure already recorded under
	 * another key (a plugin rejected while copying) is kept; one under the same key is replaced.
	 * Does nothing when there is no record: failures belong to an installed bundle.
	 */
	@Synchronized
	fun recordFailures(failures: Map<String, String>) {
		val state = read() ?: return
		val kept = state.failures.filterNot { it.pluginId in failures }
		write(state.copy(failures = kept + failures.map { (id, message) -> BundledPluginFailure(id, message) }))
	}

	/**
	 * Drops the bundled plugins' load failures and returns them; the rejected copies, recorded under
	 * their file names, and a failed sync stay. [PluginLoadFailureRecord] holds load failures from
	 * ADFA-7383 on, so a plugin that loads again drops out of the error bar.
	 */
	@Synchronized
	fun dropLoadFailures(): List<BundledPluginFailure> {
		val state = read() ?: return emptyList()
		val ids = state.pluginIds.toHashSet()
		val (dropped, kept) = state.failures.partition { it.pluginId in ids }
		if (dropped.isNotEmpty()) write(state.copy(failures = kept))
		return dropped
	}

	@Synchronized
	override fun unreportedFailures(): List<BundledPluginFailure> = read()?.failures.orEmpty().filterNot { it.reported }

	/**
	 * Marks [told] as told, and returns those that were not before. A failure recorded since [told]
	 * was read, or recorded again with another message, stays unreported.
	 */
	@Synchronized
	override fun markReported(told: Collection<BundledPluginFailure>): List<BundledPluginFailure> {
		val state = read() ?: return emptyList()
		val keys = told.mapTo(HashSet()) { it.pluginId to it.message }
		val pending = state.failures.filter { !it.reported && (it.pluginId to it.message) in keys }
		if (pending.isNotEmpty()) {
			write(state.copy(failures = state.failures.map { if (it in pending) it.copy(reported = true) else it }))
		}
		return pending
	}

	private fun Properties.indexed(prefix: String): List<String> {
		val values = ArrayList<String>()
		while (true) {
			values += getProperty("$prefix.${values.size}") ?: return values
		}
	}

	private fun Properties.failures(): List<BundledPluginFailure> {
		val failures = ArrayList<BundledPluginFailure>()
		while (true) {
			val n = failures.size
			val id = getProperty("$FAILURE.$n.id") ?: return failures
			failures +=
				BundledPluginFailure(
					pluginId = id,
					message = getProperty("$FAILURE.$n.message").orEmpty(),
					reported = getProperty("$FAILURE.$n.reported") == "true",
				)
		}
	}

	companion object {
		const val FILE_NAME = "bundled_addons.properties"

		private val logger = LoggerFactory.getLogger(BundledAddonsRecord::class.java)

		private const val FINGERPRINT = "fingerprint"
		private const val PLUGIN = "plugin"
		private const val TEMPLATE = "template"
		private const val FAILURE = "failure"

		// One instance per file, so @Synchronized serializes every caller: the setup and the screen in front
		// both read, change and rewrite the file.
		private val instances = ConcurrentHashMap<String, BundledAddonsRecord>()

		/**
		 * The record for [filesDir]. Never throws: when the path cannot be made canonical, the absolute
		 * path keys the instance, so a broken file system shows up when the record is read or written,
		 * where every caller already handles it, and not here.
		 */
		fun inFilesDir(filesDir: File): BundledAddonsRecord {
			val file = File(filesDir, FILE_NAME)
			val key =
				try {
					file.canonicalPath
				} catch (e: IOException) {
					logger.warn("Could not resolve {}, using its absolute path", file, e)
					file.absolutePath
				}
			return instances.computeIfAbsent(key) { BundledAddonsRecord(File(it)) }
		}
	}
}
