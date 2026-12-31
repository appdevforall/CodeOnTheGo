package org.appdevforall.codeonthego.assets

import android.content.Context
import androidx.annotation.WorkerThread
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.app.configuration.CpuArch
import org.appdevforall.codeonthego.assets.addons.BundledEntry
import org.appdevforall.codeonthego.assets.addons.InstalledAddon
import java.nio.file.Path

/**
 * Helper class to install assets for the IDE.
 */
sealed interface AssetsInstaller {
	companion object {
		/**
		 * Whether to use bundled assets installer or not. If `true`, bundled assets installer will
		 * be used.
		 *
		 * This is `true` for non-debug builds and for `instrumentation` builds. When updating this
		 * value, please update the corresponding value in `AndroidModuleConf.kt`.
		 */
		@Suppress("SimplifyBooleanWithConstants", "KotlinConstantConditions")
		private val USE_BUNDLED_ASSETS =
			when (BuildConfig.BUILD_TYPE) {
				"instrumentation" -> true
				"profileable" -> false
				else -> !BuildConfig.DEBUG
			}

		/**
		 * The current assets installer.
		 */
		internal val CURRENT_INSTALLER = if (USE_BUNDLED_ASSETS) BundledAssetsInstaller else SplitAssetsInstaller
	}

	/**
	 * Called before installing assets.
	 *
	 * @param context The application context.
	 * @param stagingDir The staging directory for the assets.
	 */
	suspend fun preInstall(
		context: Context,
		stagingDir: Path,
	)

	/**
	 * Called to install assets.
	 *
	 * @param context The application context.
	 * @param stagingDir The staging directory for the assets.
	 * @param cpuArch The CPU architecture of the device.
	 * @param entryName The name of the entry to install.
	 * @param progress Told how far the entry's installation has come.
	 */
	@WorkerThread
	suspend fun doInstall(
		context: Context,
		stagingDir: Path,
		cpuArch: CpuArch,
		entryName: String,
		progress: InstallProgressTracker,
	)

	/**
	 * Called after installing assets.
	 */
	suspend fun postInstall(
		context: Context,
		stagingDir: Path,
	)

	/**
	 * Returns the expected size (in bytes) of the given entry.
	 *
	 * @param entryName The name of the entry whose size is requested.
	 * @return The expected size in bytes, or 0 if unknown.
	 */
	fun expectedSize(entryName: String): Long

	/**
	 * Lists the add-on files (plugins and templates) this build bundles; none for a thin build.
	 * Call it once per installation, after [preInstall]: it also forgets the add-ons a previous
	 * installation reported through [installedAddons].
	 */
	fun listBundledAddons(context: Context): List<BundledEntry>

	/** The add-ons [doInstall] has put in place since [listBundledAddons]. */
	fun installedAddons(): List<InstalledAddon>
}
