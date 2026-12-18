package com.itsaky.androidide.plugins.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File
import java.io.Serializable
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * A large binary kept out of git (git lfs avoidance) and fetched from [url], which also serves
 * its MD5 at `[url].md5`, into [localPath] relative to the root project.
 */
data class Asset(
	val localPath: String,
	val url: String,
) : Serializable

/**
 * Downloads each of [assets] into [rootDir] unless the local copy already matches the remote
 * checksum, then verifies the download against that checksum. Paths in [skipped] are left as
 * they are.
 */
@UntrackedTask(because = "Freshness is checked against the remote checksum on every run")
abstract class DevAssetsDownloadTask : DefaultTask() {
	/** The assets to fetch. */
	@get:Input
	abstract val assets: ListProperty<Asset>

	/** [Asset.localPath]s to leave alone; each must name one of [assets]. */
	@get:Input
	abstract val skipped: ListProperty<String>

	/** The directory [Asset.localPath] is relative to. Not an output: it is the root project. */
	@get:Internal
	abstract val rootDir: DirectoryProperty

	/** Fetches every asset that is not skipped and not already up to date. */
	@TaskAction
	fun download() {
		val assets = assets.get()
		val skipped = skipped.get()
		val unknown = skipped - assets.map { it.localPath }.toSet()
		if (unknown.isNotEmpty()) {
			throw GradleException("assetsSkip names paths that are not assets of this task: ${unknown.joinToString()}")
		}

		assets.forEach { asset ->
			if (asset.localPath in skipped) {
				logger.lifecycle("Skipping ${asset.localPath} (assetsSkip).")
				return@forEach
			}

			val target = File(rootDir.get().asFile, asset.localPath)
			target.parentFile.mkdirs()

			val remoteChecksum = fetchChecksum(asset)

			if (target.exists() && fileMd5(target) == remoteChecksum) {
				logger.lifecycle("File ${asset.localPath} is up-to-date (checksum matches).")
				return@forEach
			}

			logger.lifecycle("Downloading ${asset.url} -> ${asset.localPath}")
			fetchFile(asset, target)

			val newChecksum = fileMd5(target)
			if (newChecksum != remoteChecksum) {
				throw GradleException(
					"Checksum mismatch for ${asset.localPath} (expected $remoteChecksum, got $newChecksum)",
				)
			}
		}
	}

	private fun fetchFile(
		asset: Asset,
		target: File,
	) {
		val url = URL(asset.url)
		val conn = url.openConnection() as HttpURLConnection
		conn.requestMethod = "GET"
		conn.setRequestProperty(
			"User-Agent",
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
		)
		conn.setRequestProperty("Accept", "*/*")
		conn.setRequestProperty("Connection", "keep-alive")
		conn.instanceFollowRedirects = true
		conn.connectTimeout = 10_000
		conn.readTimeout = 60_000

		try {
			val status = conn.responseCode
			if (status == HttpURLConnection.HTTP_OK) {
				conn.inputStream.use { input ->
					target.outputStream().use { output ->
						input.copyTo(output)
					}
				}
				logger.lifecycle("Downloaded ${asset.url} -> ${target.absolutePath}")
			} else {
				throw GradleException("Failed to download ${asset.url} (HTTP $status: ${conn.responseMessage})")
			}
		} finally {
			conn.disconnect()
		}
	}

	private fun fetchChecksum(asset: Asset): String {
		val checksumUrl = asset.url + ".md5"
		val conn = URL(checksumUrl).openConnection() as HttpURLConnection
		conn.requestMethod = "GET"
		conn.setRequestProperty("User-Agent", "Mozilla/5.0")
		conn.instanceFollowRedirects = true
		conn.connectTimeout = 10_000
		conn.readTimeout = 10_000

		val checksum =
			try {
				val status = conn.responseCode
				if (status != HttpURLConnection.HTTP_OK) {
					throw GradleException("Failed to fetch checksum from $checksumUrl (HTTP $status: ${conn.responseMessage})")
				}
				conn.inputStream.bufferedReader().use { it.readText().trim() }
			} finally {
				conn.disconnect()
			}

		if (!checksum.matches(Regex("^[a-fA-F0-9]{32}$"))) {
			throw GradleException(
				"Invalid MD5 checksum for ${asset.url} (got: '${checksum.take(
					50,
				)}') - the server may be returning an error page instead of the checksum",
			)
		}
		return checksum.lowercase()
	}

	private fun fileMd5(file: File): String {
		val digest = MessageDigest.getInstance("MD5")
		file.inputStream().use { input ->
			val buffer = ByteArray(8192)
			var read: Int
			while (input.read(buffer).also { read = it } > 0) {
				digest.update(buffer, 0, read)
			}
		}
		return digest.digest().joinToString("") { "%02x".format(it) }
	}
}
