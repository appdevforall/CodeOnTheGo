/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.plugins.util

import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * @author Akash Yadav
 */
object DownloadUtils {
	/**
	 * Cache entries not used for this long are deleted. Each entry can be ~200 MB and the Kotlin jar's checksum
	 * changes about twice a month, so without pruning the shared cache grows without bound.
	 */
	internal const val CACHE_RETENTION_DAYS = 30L

	/** Leftover temp files older than this come from a killed build and are deleted. */
	private const val STALE_TMP_HOURS = 1L

	private val pruned = AtomicBoolean(false)

	/** Every checksum requested in this JVM; their entries are never pruned. */
	private val requested: MutableSet<String> = ConcurrentHashMap.newKeySet()

	/**
	 * Hang protection only. The read timeout applies to each `read()`, not to the whole transfer, so these do
	 * NOT bound a slow, trickling download. Internal and mutable so tests can shorten them.
	 */
	internal var connectTimeoutMillis = 30_000

	internal var readTimeoutMillis = 60_000

	private const val LOCK_NAME = ".lock"

	/**
	 * One lock per entry in this JVM. [FileChannel.lock] is per process: a second attempt from the same JVM
	 * throws [OverlappingFileLockException] instead of waiting, so threads queue here first.
	 */
	private val entryLocks = ConcurrentHashMap<String, ReentrantLock>()

	/** Lets tests run the once-per-JVM prune again. */
	internal fun resetPruneGuardForTests() {
		pruned.set(false)
		requested.clear()
	}

	/**
	 * Download the file from the given [url] to the [destination] file. Use [sha256Checksum] to verify
	 * file integrity.
	 */
	fun downloadFile(
		url: URL,
		destination: File,
		sha256Checksum: String,
		logger: Logger,
	) {
		if (destination.isFile && MessageDigest.getInstance("SHA-256").sha256(destination) == sha256Checksum) {
			logger.info("File {} already exists and has not been tampered.", destination)
			return
		}

		if (destination.exists()) {
			logger.quiet("Checksum mismatch. Deleting {}.", destination)
			destination.deleteRecursively()
		}

		logger.quiet("Downloading {} to {}.", url, destination)
		download(url, destination, sha256Checksum, logger)
	}

	/**
	 * Like [downloadFile], but keeps a verified copy in [sharedCacheDir] (outside any checkout), keyed by
	 * [sha256Checksum], and downloads only when that copy is missing or corrupt. The file is then copied to
	 * [destination], where the build expects it.
	 *
	 * Safe for several builds (threads or processes) sharing one [sharedCacheDir]: downloads go to a unique temp
	 * file in the cache directory and are moved into place atomically after the checksum is verified. The
	 * check -> seed-or-download step runs under an exclusive lock on `<sharedCacheDir>/<sha256>/.lock` (an
	 * in-JVM lock first, then a file lock), and the cache is re-checked once the lock is held, so concurrent
	 * misses for one jar download it once per machine. Stray `*.tmp` files left by a killed build are removed by
	 * [pruneCache], which skips entries whose lock is held.
	 */
	fun downloadFileCached(
		url: URL,
		destination: File,
		sha256Checksum: String,
		sharedCacheDir: File,
		logger: Logger,
	) {
		val cached = sharedCacheDir.resolve(sha256Checksum).resolve(destination.name)
		val digest = MessageDigest.getInstance("SHA-256")
		requested.add(sha256Checksum)

		// Touch before hashing so a concurrent prune does not take the entry while we use it.
		val entryDir = cached.parentFile
		if (entryDir.isDirectory && !entryDir.setLastModified(System.currentTimeMillis())) {
			logger.debug("Unable to update the modification time of {}.", entryDir)
		}

		withEntryLock(entryDir) {
			if (cached.isFile && digest.sha256(cached) == sha256Checksum) {
				logger.info("External asset cache hit: {} (sha256 {}), not downloading.", destination.name, sha256Checksum)
			} else {
				if (cached.exists()) {
					logger.quiet("Cached file {} is corrupt. Deleting it.", cached)
					cached.deleteRecursively()
				}
				if (destination.isFile && digest.sha256(destination) == sha256Checksum) {
					// The build already has a good file (offline build, empty cache): seed the cache, no network needed.
					logger.info("Seeding external asset cache entry {} from {}.", cached, destination)
					try {
						seedCache(destination, cached, sha256Checksum)
					} catch (e: Exception) {
						logger.warn("Unable to seed external asset cache entry {}; continuing with {}.", cached, destination, e)
					}
				} else {
					logger.quiet("External asset cache miss: downloading {} to {}.", url, cached)
					download(url, cached, sha256Checksum, logger)
				}
			}
		}

		// Accepted: a rare race with another build pruning an entry over 30 days stale can fail this build once; a rerun succeeds.
		// Prune once per JVM, not once per jar. Entries requested so far are kept. A jar requested after the
		// prune whose entry is already stale (unused for 30 days) may be pruned first and then re-downloaded.
		if (pruned.compareAndSet(false, true)) {
			runCatching { pruneCache(sharedCacheDir, requested, logger) }
				.onFailure { logger.warn("Unable to prune the external asset cache {}.", sharedCacheDir, it) }
		}

		if (destination.isFile && digest.sha256(destination) == sha256Checksum) {
			return
		}

		if (destination.isDirectory) {
			destination.deleteRecursively()
		}
		destination.parentFile?.mkdirs()
		// Only the cache entry is shared, so only its check/seed/download takes the lock. The copy below reads
		// a file that is replaced atomically and writes to this build's own destination, so it needs no lock;
		// the re-download fallback does write the entry and takes it.
		val tmp = File.createTempFile(tempPrefix(destination), ".tmp", destination.parentFile)
		try {
			try {
				Files.copy(cached.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
			} catch (e: NoSuchFileException) {
				// The entry vanished between the check and the copy (pruned by another build): fetch it again once.
				logger.warn("Cache entry {} disappeared; downloading again.", cached)
				withEntryLock(entryDir) {
					if (!(cached.isFile && digest.sha256(cached) == sha256Checksum)) {
						download(url, cached, sha256Checksum, logger)
					}
				}
				Files.copy(cached.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
			moveAtomically(tmp, destination)
		} finally {
			tmp.delete()
		}
	}

	/** Runs [action] holding the in-JVM lock and then an exclusive file lock for the cache entry [entryDir]. */
	private fun <T> withEntryLock(
		entryDir: File,
		action: () -> T,
	): T {
		if (!entryDir.isDirectory && !entryDir.mkdirs() && !entryDir.isDirectory) {
			throw GradleException("Unable to create directory $entryDir")
		}
		val lockFile = File(entryDir, LOCK_NAME)
		val jvmLock = entryLocks.computeIfAbsent(lockFile.canonicalPath) { ReentrantLock() }
		jvmLock.lock()
		try {
			FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
				val fileLock = channel.lock()
				try {
					return action()
				} finally {
					fileLock.release()
				}
			}
		} finally {
			jvmLock.unlock()
		}
	}

	/**
	 * Delete entries under [cacheRoot] whose modification time is older than [CACHE_RETENTION_DAYS], except
	 * those named in [keep] or whose `.lock` is held by another build, and delete `*.tmp` files older than an hour
	 * in the directories scanned. Symbolic links are never followed. Failures only warn, since another build may be using or deleting the same entry.
	 */
	internal fun pruneCache(
		cacheRoot: File,
		keep: Set<String>,
		logger: Logger,
		now: Long = System.currentTimeMillis(),
	) {
		val entryCutoff = now - TimeUnit.DAYS.toMillis(CACHE_RETENTION_DAYS)
		val tmpCutoff = now - TimeUnit.HOURS.toMillis(STALE_TMP_HOURS)

		fun deleteStaleTmp(dir: File) {
			dir
				.listFiles { f ->
					f.name.endsWith(".tmp") && !Files.isSymbolicLink(f.toPath()) && f.isFile && f.lastModified() < tmpCutoff
				}?.forEach { if (!it.delete() && it.exists()) logger.warn("Unable to delete stale temp file {}.", it) }
		}

		deleteStaleTmp(cacheRoot)
		for (entry in cacheRoot.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) } ?: return) {
			if (entry.name !in keep && entry.lastModified() < entryCutoff) {
				deleteStaleEntry(entry, logger)
			} else {
				deleteStaleTmp(entry)
			}
		}
	}

	/** Deletes [entry] unless its `.lock` is held (by this JVM or another process); holds the lock while deleting. */
	private fun deleteStaleEntry(
		entry: File,
		logger: Logger,
	) {
		val lockFile = File(entry, LOCK_NAME)
		var channel: FileChannel? = null
		var fileLock: FileLock? = null
		try {
			if (lockFile.isFile && !Files.isSymbolicLink(lockFile.toPath())) {
				channel = FileChannel.open(lockFile.toPath(), StandardOpenOption.WRITE)
				fileLock =
					try {
						channel.tryLock()
					} catch (e: OverlappingFileLockException) {
						null
					}
				if (fileLock == null) {
					logger.quiet("Skipping external asset cache entry {}: in use.", entry)
					return
				}
			}
			logger.quiet("Deleting unused external asset cache entry {}.", entry)
			deleteTreeWithoutFollowingLinks(entry.toPath())
		} catch (e: java.io.IOException) {
			logger.warn("Unable to delete cache entry {}; it may be in use.", entry, e)
		} finally {
			runCatching { fileLock?.release() }
			runCatching { channel?.close() }
		}
	}

	private fun deleteTreeWithoutFollowingLinks(root: Path) {
		Files.walkFileTree(
			root,
			object : SimpleFileVisitor<Path>() {
				override fun visitFile(
					file: Path,
					attrs: BasicFileAttributes,
				): FileVisitResult {
					Files.deleteIfExists(file)
					return FileVisitResult.CONTINUE
				}

				override fun postVisitDirectory(
					dir: Path,
					exc: java.io.IOException?,
				): FileVisitResult {
					Files.deleteIfExists(dir)
					return FileVisitResult.CONTINUE
				}
			},
		)
	}

	/** `File.createTempFile` needs a prefix of at least 3 characters; asset names can be shorter. */
	private fun tempPrefix(file: File) = "dl-${file.name}"

	/** Copy [source] into the cache at [target] through a temp file, verifying the checksum before the atomic move. */
	private fun seedCache(
		source: File,
		target: File,
		sha256Checksum: String,
	) {
		val dir = target.parentFile!!
		if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
			throw GradleException("Unable to create directory $dir")
		}
		val tmp = File.createTempFile(tempPrefix(target), ".tmp", dir)
		try {
			Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
			if (MessageDigest.getInstance("SHA-256").sha256(tmp) != sha256Checksum) {
				throw GradleException("File $source changed while seeding the cache.")
			}
			moveAtomically(tmp, target)
		} finally {
			tmp.delete()
		}
	}

	/**
	 * Download [url] to a temp file next to [target], verify the checksum, then move it to [target]. Retries
	 * the whole download once on an [java.io.IOException] (not on a checksum mismatch); each attempt uses a
	 * fresh temp file. See [connectTimeoutMillis] for what the timeouts do and do not cover.
	 */
	private fun download(
		url: URL,
		target: File,
		sha256Checksum: String,
		logger: Logger,
	) {
		try {
			downloadOnce(url, target, sha256Checksum, logger)
		} catch (e: java.io.IOException) {
			logger.warn("Download of {} failed ({}); retrying once.", url, e.toString())
			downloadOnce(url, target, sha256Checksum, logger)
		}
	}

	private fun downloadOnce(
		url: URL,
		target: File,
		sha256Checksum: String,
		logger: Logger,
	) {
		val dir = target.parentFile!!
		if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
			throw GradleException("Unable to create directory $dir")
		}

		val digest = MessageDigest.getInstance("SHA-256")
		val tmp = File.createTempFile(tempPrefix(target), ".tmp", dir)
		try {
			val connection: URLConnection = url.openConnection()
			(connection as? HttpURLConnection)?.instanceFollowRedirects = true
			connection.connectTimeout = connectTimeoutMillis
			connection.readTimeout = readTimeoutMillis

			DigestInputStream(connection.getInputStream(), digest).use { input ->
				tmp.outputStream().use { output -> input.copyTo(output) }
			}

			var checksum = BigInteger(1, digest.digest()).toString(16)
			if (checksum.length < 64) {
				checksum = "0".repeat(64 - checksum.length) + checksum
			}

			if (checksum != sha256Checksum) {
				logger.error("Checksum mismatch. expected={} actual={}.", sha256Checksum, checksum)
				throw GradleException("Unable to download file $url. Checksum mismatch. expected=$sha256Checksum actual=$checksum.")
			}

			moveAtomically(tmp, target)
		} finally {
			tmp.delete()
		}
	}

	private fun moveAtomically(
		from: File,
		to: File,
	) {
		try {
			Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		} catch (e: java.nio.file.AtomicMoveNotSupportedException) {
			Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
		}
	}
}
