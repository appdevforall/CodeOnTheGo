package org.appdevforall.codeonthego.assets.addons

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.appdevforall.codeonthego.activities.areIdeToolsInstalled
import org.appdevforall.codeonthego.assets.AssetsInstaller
import org.appdevforall.codeonthego.assets.BundledAssetsInstaller
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.loaders.PluginLoader
import org.appdevforall.codeonthego.utils.Environment
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs [BundleSync] at most once per process, from the plugin system's start-up, before plugins
 * load: the synced set then loads once. [state] tells the main screen when to show a progress bar
 * and when the bundle's failures are recorded.
 */
object BundleSyncAtStart {
	/** Failure key for a sync that did not finish; the error bar lists it like a plugin. */
	const val SYNC_FAILURE_KEY = "bundled add-ons"

	private val logger = LoggerFactory.getLogger(BundleSyncAtStart::class.java)
	private val mutableState = MutableStateFlow(BundleSyncState.NOT_STARTED)
	private val claimed = AtomicBoolean(false)
	val state: StateFlow<BundleSyncState> = mutableState.asStateFlow()

	/** Call before launching the start-up coroutine. */
	fun begin() {
		mutableState.value = BundleSyncState.CHECKING
	}

	/** Call once the sync is over and plugins start to load: the main screen takes its progress bar down. */
	fun loading() {
		mutableState.compareAndSet(BundleSyncState.SYNCING, BundleSyncState.LOADING)
	}

	/** Call when start-up is over, or when the plugin system fails to start, whatever happened. */
	fun end() {
		mutableState.value = BundleSyncState.IDLE
	}

	/**
	 * Syncs the build's bundle when it is not the recorded one. True when it synced. Never throws
	 * but for cancellation: on an error the old record stays, so the sync runs again next start,
	 * and the error is recorded for the error bar. Leaves [state] at [BundleSyncState.SYNCING] after a sync,
	 * for [loading] and then [end] to move on.
	 */
	fun run(
		context: Context,
		manager: PluginManager,
	): Boolean {
		// A retried start-up (the loader un-claims itself on a failure) must not sync a second time.
		if (!claimed.compareAndSet(false, true)) return false
		val record = BundledAddonsRecord.inFilesDir(context.filesDir)
		return try {
			// Before setup has finished, the asset phase installs the bundle (ADFA-7238).
			if (!areIdeToolsInstalled()) {
				false
			} else {
				val release = AssetsInstaller.CURRENT_INSTALLER is BundledAssetsInstaller
				withBundleSource(release, Environment.SPLIT_ASSETS_ZIP, { AssetManagerBundleSource(context.assets) }) { source ->
					syncIfNeeded(context, manager, record, source)
				} ?: false
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			logger.error("Could not apply the bundled add-ons", e)
			// Only lands when a record exists; without one there is no installed bundle to fail.
			runCatching { record.recordFailures(mapOf(SYNC_FAILURE_KEY to (e.message ?: e.toString()))) }
			false
		} finally {
			if (mutableState.value == BundleSyncState.CHECKING) end()
		}
	}

	private fun syncIfNeeded(
		context: Context,
		manager: PluginManager,
		record: BundledAddonsRecord,
		source: BundleSource,
	): Boolean {
		val sync =
			BundleSync(
				record = record,
				pluginsDir = File(context.filesDir, "plugins"),
				templatesDir = Environment.TEMPLATES_DIR,
				readPluginId = { PluginLoader(context, it).getPluginMetadata()?.id },
				signatureOf = { PluginLoader(context, it).getSignatureHash() },
				uninstallPlugin = { id, keepData -> manager.uninstallPlugin(id, keepData) },
			)
		val entries = BundledAddons.list(source)
		if (!sync.isNeeded(entries)) return false
		mutableState.value = BundleSyncState.SYNCING
		val state = sync.sync(source, entries)
		logger.info("Applied the bundled add-ons: {} plugins, {} templates", state.pluginIds.size, state.templateFiles.size)
		return true
	}

	/**
	 * Runs [block] on the build's bundle: the APK assets in a release build, [splitZip] in a debug
	 * one. When the zip is gone, nothing is known about the bundle and [block] does not run:
	 * deleting the zip after setup must not remove the bundled add-ons.
	 */
	internal fun <T> withBundleSource(
		release: Boolean,
		splitZip: File,
		assets: () -> BundleSource,
		block: (BundleSource) -> T,
	): T? {
		if (release) return block(assets())
		if (!splitZip.isFile) return null
		return ZipFile(splitZip).use { block(ZipBundleSource(it)) }
	}
}
