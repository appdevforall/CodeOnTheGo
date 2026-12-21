package org.appdevforall.codeonthego.assets.addons

import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Failures the error bar tells the user about once ([reportFailures]). */
interface FailureLog {
	/** The failures the user has not been told about, in the order recorded. */
	fun unreportedFailures(): List<BundledPluginFailure>

	/** Marks [told] as told, matching on plugin ID and message, and returns those that were not before. */
	fun markReported(told: Collection<BundledPluginFailure>): List<BundledPluginFailure>
}

/**
 * The plugins that failed in the last recorded load, bundled and user-installed alike, and whether
 * the user has been told (ADFA-7383). Loads are recorded at start-up, in setup's reload, and in the
 * Add-ons Manager's installs and reloads. [update] replaces the list after each one, keeping a failure
 * the user was told about as told while its message stays the same, so a plugin that fails every
 * load shows the bar once. A plugin that loads again drops out, as does one that is no longer
 * installed ([forget]), and if it fails later it is new.
 *
 * Kept apart from [BundledAddonsRecord], whose failures are the bundle's rejected copies and are
 * replaced with each sync. A missing or unreadable file reads as no failures.
 */
class PluginLoadFailureRecord(
	private val file: File,
) : FailureLog {
	@Synchronized
	fun read(): List<BundledPluginFailure> {
		if (!file.isFile) return emptyList()
		return try {
			val props = Properties()
			file.inputStream().use { props.load(it) }
			val failures = ArrayList<BundledPluginFailure>()
			while (true) {
				val n = failures.size
				val id = props.getProperty("$FAILURE.$n.id") ?: break
				failures +=
					BundledPluginFailure(
						pluginId = id,
						message = props.getProperty("$FAILURE.$n.message").orEmpty(),
						reported = props.getProperty("$FAILURE.$n.reported") == "true",
					)
			}
			failures
		} catch (e: IOException) {
			logger.warn("Could not read {}", file, e)
			emptyList()
		} catch (e: IllegalArgumentException) {
			// Properties.load on a malformed escape.
			logger.warn("Could not read {}", file, e)
			emptyList()
		}
	}

	/**
	 * Replaces the list with [current] (plugin ID to message), the failures of the load just finished.
	 * A failure in [alsoTold], told and recorded elsewhere, counts as told as well.
	 */
	@Synchronized
	fun update(
		current: Map<String, String>,
		alsoTold: Collection<BundledPluginFailure> = emptyList(),
	) {
		val before = read()
		val told = (before + alsoTold).filter { it.reported }.mapTo(HashSet()) { it.pluginId to it.message }
		val after =
			current.entries
				.sortedBy { it.key }
				.map { (id, message) -> BundledPluginFailure(id, message, reported = (id to message) in told) }
		if (after != before) write(after)
	}

	/** Drops [pluginId]'s failure, as when it is uninstalled: no load is left to say it is gone. */
	@Synchronized
	fun forget(pluginId: String) {
		val before = read()
		val after = before.filterNot { it.pluginId == pluginId }
		if (after != before) write(after)
	}

	@Synchronized
	override fun unreportedFailures(): List<BundledPluginFailure> = read().filterNot { it.reported }

	@Synchronized
	override fun markReported(told: Collection<BundledPluginFailure>): List<BundledPluginFailure> {
		val failures = read()
		val keys = told.mapTo(HashSet()) { it.pluginId to it.message }
		val pending = failures.filter { !it.reported && (it.pluginId to it.message) in keys }
		if (pending.isNotEmpty()) {
			write(failures.map { if (it in pending) it.copy(reported = true) else it })
		}
		return pending
	}

	private fun write(failures: List<BundledPluginFailure>) {
		val props = Properties()
		failures.forEachIndexed { n, failure ->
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

	companion object {
		/**
		 * Records the failures of the load just finished, read from [failures], in [filesDir], and moves
		 * the bundled plugins' load failures out of [BundledAddonsRecord], keeping a failure the user
		 * dismissed there as told. Returns the error that stopped it, if any: the plugins are unaffected.
		 * A [BundledAddonsRecord] failure stays until this record holds the load's failures.
		 *
		 * The error bar marks [BundledAddonsRecord] before this record ([addonFailureLogs]), so a Dismiss
		 * that lands before the bundle is read is carried over by [update], one that lands after the drop
		 * finds the failure here, and one in between is carried over from what the drop returns.
		 */
		fun recordLoad(
			filesDir: File,
			failures: () -> Map<String, String>,
		): Exception? =
			try {
				val bundle = BundledAddonsRecord.inFilesDir(filesDir)
				val record = inFilesDir(filesDir)
				val bundleFailures = bundle.read()?.failures.orEmpty()
				record.update(failures(), alsoTold = bundleFailures)
				// Each record locks only itself, so a Dismiss may have marked the bundle since it was read.
				record.markReported(bundle.dropLoadFailures().filter { it.reported })
				null
			} catch (e: Exception) {
				// Not only IOException: an unexpected error here must not stop the rest of start-up.
				e
			}

		const val FILE_NAME = "plugin_load_failures.properties"

		private const val FAILURE = "failure"

		private val logger = LoggerFactory.getLogger(PluginLoadFailureRecord::class.java)

		// One instance per file, so @Synchronized serializes the start-up, the setup and the screen in front.
		private val instances = ConcurrentHashMap<String, PluginLoadFailureRecord>()

		/** The record for [filesDir]. Never throws, as [BundledAddonsRecord.inFilesDir]. */
		fun inFilesDir(filesDir: File): PluginLoadFailureRecord {
			val file = File(filesDir, FILE_NAME)
			val key =
				try {
					file.canonicalPath
				} catch (e: IOException) {
					logger.warn("Could not resolve {}, using its absolute path", file, e)
					file.absolutePath
				}
			return instances.computeIfAbsent(key) { PluginLoadFailureRecord(File(it)) }
		}
	}
}
