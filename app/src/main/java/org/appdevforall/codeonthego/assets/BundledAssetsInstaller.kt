package org.appdevforall.codeonthego.assets

import android.content.Context
import androidx.annotation.WorkerThread
import com.aayushatharva.brotli4j.decoder.BrotliInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.adfa.constants.ANDROID_SDK_ZIP
import org.adfa.constants.DOCUMENTATION_DB
import org.adfa.constants.GRADLE_API_NAME_JAR
import org.adfa.constants.GRADLE_API_NAME_JAR_BR
import org.adfa.constants.GRADLE_API_NAME_JAR_ZIP
import org.adfa.constants.GRADLE_DISTRIBUTION_ARCHIVE_NAME
import org.adfa.constants.LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME
import org.adfa.constants.PLUGIN_MAVEN_REPO_ZIP_BR
import org.adfa.constants.TEMPLATE_CORE_ARCHIVE
import org.adfa.constants.TEMPLATE_CORE_ARCHIVE_BR
import org.appdevforall.codeonthego.app.configuration.CpuArch
import org.appdevforall.codeonthego.assets.addons.AssetManagerBundleSource
import org.appdevforall.codeonthego.assets.addons.BundleSource
import org.appdevforall.codeonthego.assets.addons.BundledAddons
import org.appdevforall.codeonthego.managers.ToolsManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.TerminalInstaller
import org.appdevforall.codeonthego.utils.retryOnceOnNoSuchFile
import org.appdevforall.codeonthego.utils.throwIfNotSuccess
import org.appdevforall.codeonthego.utils.withTempZipChannel
import org.appdevforall.codeonthego.utils.writeBrotliAssetToPath
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

data object BundledAssetsInstaller : BaseAssetsInstaller() {
	private val logger = LoggerFactory.getLogger(BundledAssetsInstaller::class.java)

	// Do nothing here
	// All assets (including bootstrap packages) will be read directly from the assets input stream
	override suspend fun preInstall(
		context: Context,
		stagingDir: Path,
	): Unit = Unit

	@OptIn(ExperimentalPathApi::class)
	@WorkerThread
	override suspend fun doInstall(
		context: Context,
		stagingDir: Path,
		cpuArch: CpuArch,
		entryName: String,
		progress: InstallProgressTracker,
	): Unit =
		withContext(Dispatchers.IO) {
			val assets = context.assets

			// An asset stream's available() is the asset's whole remaining length.
			fun track(stream: InputStream) = progress.track(entryName, stream, stream.available().toLong())
			when (entryName) {
				GRADLE_DISTRIBUTION_ARCHIVE_NAME,
				ANDROID_SDK_ZIP,
				-> {
					val destDir = destinationDirForArchiveEntry(entryName).toPath()
					if (Files.exists(destDir)) {
						destDir.deleteRecursively()
					}
					Files.createDirectories(destDir)
					val assetPath = ToolsManager.getCommonAsset("$entryName.br")
					track(assets.open(assetPath)).use { assetStream ->
						BrotliInputStream(assetStream).use { srcStream ->
							AssetsInstallationHelper.extractZipToDir(srcStream, destDir)
						}
					}
				}

				LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> {
					val destDir = destinationDirForArchiveEntry(entryName).toPath()
					if (Files.exists(destDir)) {
						destDir.deleteRecursively()
					}
					Files.createDirectories(destDir)
					// 1) harvested repo
					track(assets.open(ToolsManager.getCommonAsset("$entryName.br"))).use { assetStream ->
						BrotliInputStream(assetStream).use { srcStream ->
							AssetsInstallationHelper.extractZipToDir(srcStream, destDir)
						}
					}
					// 2) plugin coordinate overlay -- merged (no wipe) into the same repo
					assets.open(ToolsManager.getCommonAsset(PLUGIN_MAVEN_REPO_ZIP_BR)).use { assetStream ->
						BrotliInputStream(assetStream).use { srcStream ->
							AssetsInstallationHelper.extractZipToDir(srcStream, destDir)
						}
					}
					logger.debug("Merged plugin coordinates into {}", destDir)
				}

				GRADLE_API_NAME_JAR_ZIP -> {
					val assetPath = ToolsManager.getCommonAsset(GRADLE_API_NAME_JAR_BR)
					BrotliInputStream(track(assets.open(assetPath))).use { input ->
						val destFile = Environment.GRADLE_GEN_JARS.resolve(GRADLE_API_NAME_JAR)
						destFile.outputStream().use { output ->
							input.copyTo(output)
						}
					}
				}

				TEMPLATE_CORE_ARCHIVE -> {
					val assetPath = ToolsManager.getCommonAsset(TEMPLATE_CORE_ARCHIVE_BR)
					BrotliInputStream(track(assets.open(assetPath))).use { input ->
						val destFile = Environment.TEMPLATES_DIR.resolve(TEMPLATE_CORE_ARCHIVE)
						destFile.outputStream().use { output ->
							input.copyTo(output)
						}
					}
				}

				AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME -> {
					val assetPath =
						ToolsManager.getCommonAsset("${AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME}.br")

					val result =
						retryOnceOnNoSuchFile(
							onFirstFailure = { Files.createDirectories(stagingDir) },
							onSecondFailure = { e2 ->
								throw IOException(
									context.getString(R.string.terminal_installation_failed_low_storage),
									e2,
								)
							},
						) {
							withTempZipChannel(
								stagingDir = stagingDir,
								prefix = "bootstrap",
								writeTo = { path -> writeBrotliAssetToPath(context, assetPath, path, ::track) },
								useChannel = { ch ->
									TerminalInstaller.installIfNeeded(context, ch, onProgress = progress::onTerminalProgress)
								},
							)
						}

					// Every non-Success result must throw, or this entry's async job reports
					// STATUS_FINISHED and install() sees no failure even though the terminal
					// never installed -- shared with SplitAssetsInstaller's equivalent branch
					// so the two can't drift out of sync again.
					result.throwIfNotSuccess(context)
				}

				DOCUMENTATION_DB -> {
					BrotliInputStream(track(assets.open(ToolsManager.getDatabaseAsset("${DOCUMENTATION_DB}.br")))).use { input ->
						Environment.DOC_DB.outputStream().use { output ->
							input.copyTo(output)
						}
					}
				}

				AssetsInstallationHelper.PLUGIN_ARTIFACTS_ZIP -> {
					logger.debug("Extracting plugin artifacts from '{}'", entryName)
					val pluginDir =
						Environment.PLUGIN_API_JAR.parentFile
							?: throw IllegalStateException("Plugin API parent directory is null")
					val pluginDirPath = pluginDir.toPath().toAbsolutePath().normalize()
					if (Files.exists(pluginDirPath)) {
						pluginDirPath.deleteRecursively()
					}
					Files.createDirectories(pluginDirPath)

					val assetPath = ToolsManager.getCommonAsset("$entryName.br")
					track(assets.open(assetPath)).use { assetStream ->
						BrotliInputStream(assetStream).use { brotliStream ->
							AssetsInstallationHelper.extractZipToDir(brotliStream, pluginDirPath)
						}
					}
					logger.debug("Completed extracting plugin artifacts")
				}

				else -> {
					if (!BundledAddons.isAddonEntry(entryName)) {
						throw IllegalStateException("Unknown entry: $entryName")
					}
					track(assets.open(entryName)).use { installBundledAddon(context, entryName, it) }
				}
			}
		}

	override fun bundleSource(context: Context): BundleSource = AssetManagerBundleSource(context.assets)

	override fun expectedSize(entryName: String): Long =
		when (entryName) {
			GRADLE_DISTRIBUTION_ARCHIVE_NAME -> 63399283L
			ANDROID_SDK_ZIP -> 254814511L
			DOCUMENTATION_DB -> 297763377L
			LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> 97485855L
			AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME -> 124120151L
			GRADLE_API_NAME_JAR_ZIP -> 29447748L
			AssetsInstallationHelper.PLUGIN_ARTIFACTS_ZIP -> 86442L
			TEMPLATE_CORE_ARCHIVE -> 133120L
			else -> 0L
		}

	private fun destinationDirForArchiveEntry(entryName: String): File =
		when (entryName) {
			GRADLE_DISTRIBUTION_ARCHIVE_NAME -> Environment.GRADLE_DISTS
			ANDROID_SDK_ZIP -> Environment.ANDROID_HOME
			LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> Environment.LOCAL_MAVEN_DIR
			GRADLE_API_NAME_JAR_ZIP -> Environment.GRADLE_GEN_JARS
			else -> throw IllegalStateException("Entry '$entryName' is not expected to be an archive")
		}
}
