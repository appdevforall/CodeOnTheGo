package org.appdevforall.codeonthego.assets

import android.content.Context
import androidx.annotation.WorkerThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.adfa.constants.ANDROID_SDK_ZIP
import org.adfa.constants.DOCUMENTATION_DB
import org.adfa.constants.GRADLE_API_NAME_JAR_ZIP
import org.adfa.constants.GRADLE_DISTRIBUTION_ARCHIVE_NAME
import org.adfa.constants.LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME
import org.adfa.constants.PLUGIN_MAVEN_REPO_ZIP_NAME
import org.adfa.constants.TEMPLATE_CORE_ARCHIVE
import org.appdevforall.codeonthego.app.configuration.CpuArch
import org.appdevforall.codeonthego.assets.addons.BundleSource
import org.appdevforall.codeonthego.assets.addons.BundledAddons
import org.appdevforall.codeonthego.assets.addons.ZipBundleSource
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.TerminalInstaller
import org.appdevforall.codeonthego.utils.retryOnceOnNoSuchFile
import org.appdevforall.codeonthego.utils.throwIfNotSuccess
import org.appdevforall.codeonthego.utils.withTempZipChannel
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.system.measureTimeMillis

data object SplitAssetsInstaller : BaseAssetsInstaller() {
	private val logger = LoggerFactory.getLogger(SplitAssetsInstaller::class.java)
	private lateinit var zipFile: ZipFile

	override suspend fun preInstall(
		context: Context,
		stagingDir: Path,
	): Unit =
		withContext(Dispatchers.IO) {
			if (!Environment.SPLIT_ASSETS_ZIP.exists()) {
				throw MissingSplitAssetsZipException(Environment.SPLIT_ASSETS_ZIP)
			}

			zipFile = ZipFile(Environment.SPLIT_ASSETS_ZIP)
		}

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
			val entry =
				zipFile.getEntry(entryName)
					?: throw FileNotFoundException(context.getString(R.string.err_asset_entry_not_found, entryName))
			val time =
				measureTimeMillis {
					progress.track(entryName, zipFile.getInputStream(entry), entry.size).use { zipInput ->
						when (entry.name) {
							GRADLE_DISTRIBUTION_ARCHIVE_NAME,
							ANDROID_SDK_ZIP,
							GRADLE_API_NAME_JAR_ZIP,
							-> {
								val destDir = destinationDirForArchiveEntry(entry.name).toPath()
								if (Files.exists(destDir)) {
									destDir.deleteRecursively()
								}
								Files.createDirectories(destDir)
								logger.debug("Extracting '{}' to dir: {}", entry.name, destDir)
								AssetsInstallationHelper.extractZipToDir(zipInput, destDir)
								logger.debug("Completed extracting '{}' to dir: {}", entry.name, destDir)
							}

							LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> {
								val destDir = destinationDirForArchiveEntry(entry.name).toPath()
								if (Files.exists(destDir)) {
									destDir.deleteRecursively()
								}
								Files.createDirectories(destDir)
								// 1) harvested repo
								AssetsInstallationHelper.extractZipToDir(zipInput, destDir)
								// 2) plugin coordinate overlay from the split assets zip -- merged (no wipe)
								val overlay = zipFile.getEntry(PLUGIN_MAVEN_REPO_ZIP_NAME)
								if (overlay == null) {
									throw FileNotFoundException(
										context.getString(R.string.err_asset_entry_not_found, PLUGIN_MAVEN_REPO_ZIP_NAME),
									)
								}
								zipFile.getInputStream(overlay).use { overlayInput ->
									AssetsInstallationHelper.extractZipToDir(overlayInput, destDir)
								}
								logger.debug("Merged plugin coordinates into {}", destDir)
							}

							TEMPLATE_CORE_ARCHIVE -> {
								val coreCgt = Environment.TEMPLATES_DIR.resolve(TEMPLATE_CORE_ARCHIVE)
								coreCgt.outputStream().use { output ->
									zipInput.copyTo(output)
								}
							}

							AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME -> {
								logger.debug("Extracting 'bootstrap.zip' to dir: {}", stagingDir)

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
											writeTo = { path ->
												progress.track(entryName, zipFile.getInputStream(entry), entry.size).use { freshZipInput ->
													Files.newOutputStream(path).use { out ->
														freshZipInput.copyTo(out)
													}
												}
											},
											useChannel = { ch ->
												TerminalInstaller.installIfNeeded(context, ch, onProgress = progress::onTerminalProgress)
											},
										)
									}

								// Every non-Success result must throw, or this entry's async job reports
								// STATUS_FINISHED and install() sees no failure even though the terminal
								// never installed -- shared with BundledAssetsInstaller's equivalent
								// branch so the two can't drift out of sync again.
								result.throwIfNotSuccess(context)

								logger.debug("Completed extracting 'bootstrap.zip' to dir: {}", stagingDir)
							}

							DOCUMENTATION_DB -> {
								logger.debug("Extracting '{}' to {}", DOCUMENTATION_DB, Environment.DOC_DB)

								// prefer already extracted documentation.db -- only in debug builds
								val splitDb = Environment.DOWNLOAD_DIR.resolve(DOCUMENTATION_DB)
								if (splitDb.exists() && splitDb.isFile) {
									splitDb.inputStream()
								} else {
									zipInput
								}.use { stream ->
									Environment.DOC_DB.outputStream().use { output ->
										stream.copyTo(output)
									}
								}
								logger.debug("Completed extracting '{}' to {}", DOCUMENTATION_DB, Environment.DOC_DB)
							}

							AssetsInstallationHelper.PLUGIN_ARTIFACTS_ZIP -> {
								logger.debug("Extracting plugin artifacts from '{}'", entry.name)
								val pluginDir =
									Environment.PLUGIN_API_JAR.parentFile
										?: throw IllegalStateException("Plugin API parent directory is null")
								val pluginDirPath = pluginDir.toPath().toAbsolutePath().normalize()
								if (Files.exists(pluginDirPath)) {
									pluginDirPath.deleteRecursively()
								}
								Files.createDirectories(pluginDirPath)

								AssetsInstallationHelper.extractZipToDir(zipInput, pluginDirPath)
								logger.debug("Completed extracting plugin artifacts")
							}

							else -> {
								if (!BundledAddons.isAddonEntry(entryName)) {
									throw IllegalStateException("Unknown entry: $entryName")
								}
								installBundledAddon(context, entryName, zipInput)
							}
						}
					}
				}
			logger.info("Extraction of '{}' completed in {}ms", entry.name, time)
		}

	override fun bundleSource(context: Context): BundleSource = ZipBundleSource(zipFile)

	override suspend fun postInstall(
		context: Context,
		stagingDir: Path,
	) {
		withContext(Dispatchers.IO) {
			if (::zipFile.isInitialized) {
				try {
					zipFile.close()
				} catch (e: Exception) {
					logger.warn("Failed to close assets zip file", e)
				}
			}
		}
		super.postInstall(context, stagingDir)
	}

	override fun expectedSize(entryName: String): Long =
		when (entryName) {
			GRADLE_DISTRIBUTION_ARCHIVE_NAME -> 137260932L
			ANDROID_SDK_ZIP -> 286625871L
			DOCUMENTATION_DB -> 224296960L
			LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> 215389106L
			AssetsInstallationHelper.BOOTSTRAP_ENTRY_NAME -> 456462823L
			GRADLE_API_NAME_JAR_ZIP -> 46758608L
			TEMPLATE_CORE_ARCHIVE -> 702001L
			else -> 0L
		}

	private fun destinationDirForArchiveEntry(entryName: String): File =
		when (entryName) {
			GRADLE_DISTRIBUTION_ARCHIVE_NAME -> Environment.GRADLE_DISTS
			ANDROID_SDK_ZIP -> Environment.ANDROID_HOME
			LOCAL_MAVEN_REPO_ARCHIVE_ZIP_NAME -> Environment.LOCAL_MAVEN_DIR
			GRADLE_API_NAME_JAR_ZIP -> Environment.GRADLE_GEN_JARS
			TEMPLATE_CORE_ARCHIVE -> Environment.TEMPLATES_DIR
			else -> throw IllegalStateException("Entry '$entryName' is not expected to be an archive")
		}
}
