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
import java.io.IOException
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

	private const val LOCK_SUFFIX = ".lock"

	private const val LOCK_POLL_MILLIS = 100L

	/**
	 * How long to wait for an entry lock held by another thread or build before going on without it. A duplicate
	 * download is safe (unique temp files, checksum before the atomic move), so a stuck holder must not hang
	 * this build. Internal and mutable so tests can shorten it.
	 */
	internal var lockWaitMillis = 15 * 60 * 1000L

	/** Runs in [pruneCache] once an entry is locked, before its age is checked again. Tests only. */
	internal var pruneRecheckHook: ((File) -> Unit)? = null

	/** Runs in [downloadFileCached] after the entry is verified, just before it is copied. Tests only. */
	internal var beforeCopyHook: (() -> Unit)? = null

	/**
	 * Lock-file channels kept open on purpose, by canonical lock path. A channel lands here when its file is
	 * already locked in this JVM by a copy of this class loaded by another classloader (so [entryLocks] did not
	 * serialize us and [FileChannel.tryLock] threw [OverlappingFileLockException]). Closing ANY channel on the
	 * file releases ALL locks this process holds on it (POSIX), including the other copy's, so we never close
	 * these. At most one is kept per lock file and it is reused by later calls, so the cost is one descriptor.
	 */
	private val retainedChannels = ConcurrentHashMap<String, FileChannel>()

	/**
	 * One lock per entry in this JVM, keyed by the canonical path of the lock file. [FileChannel.lock] is per
	 * process: a second attempt from the same JVM throws [OverlappingFileLockException], and closing any channel
	 * on the lock file releases the locks this process holds on it (POSIX). So every code path takes this lock
	 * first and opens a channel on the lock file only while holding it.
	 */
	private val entryLocks = ConcurrentHashMap<String, ReentrantLock>()

	/**
	 * The cache could not be used (cannot create or write into the entry, or open or take its file lock); see the
	 * fallback.
	 */
	private class CacheUnavailableException(
		cause: IOException,
	) : IOException(cause.toString(), cause)

	/** Lets tests run the once-per-JVM prune again. */
	internal fun resetPruneGuardForTests() {
		pruned.set(false)
		requested.clear()
		retainedChannels.values.forEach { runCatching { it.close() } }
		retainedChannels.clear()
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
	 * check -> download step runs under an exclusive lock on `<sharedCacheDir>/<sha256>.lock`, a sibling
	 * of the entry directory `<sharedCacheDir>/<sha256>` (an in-JVM lock first, then a file lock), and the cache
	 * is re-checked once the lock is held, so concurrent misses for one jar download it once per machine. Stray
	 * `*.tmp` files left by a killed build are removed by [pruneCache], which skips entries whose lock is held.
	 *
	 * A [destination] that already has the expected checksum is used at once, without taking any lock; the cache
	 * entry is marked as used, and seeded from [destination] if it is missing or corrupt.
	 *
	 * Waiting for a lock is bounded by [lockWaitMillis]. On expiry this logs a warning and goes on without the
	 * lock: a duplicate download is safe, a hang is not. The same applies when this JVM already holds the file
	 * lock through another classloader's copy of this class ([OverlappingFileLockException]).
	 *
	 * If the cache cannot be used at all (the entry directory cannot be created, or the lock file cannot be
	 * opened or locked, it is a symbolic link, or the entry is not writable: read-only Gradle home, NFS without
	 * lock support), this logs a warning and downloads the file straight to [destination].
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

		if (destination.isFile && digest.sha256(destination) == sha256Checksum) {
			// Do not wait for another build's download when there is nothing to fetch. Seeding the cache (so other
			// checkouts can build offline) needs no lock either: it uses a unique temp file and an atomic move.
			if (!isValidEntry(cached, sha256Checksum)) {
				logger.info("Seeding external asset cache entry {} from {}.", cached, destination)
				try {
					seedCache(destination, cached, sha256Checksum)
				} catch (e: Exception) {
					logger.warn("Unable to seed external asset cache entry {} ({}); continuing with {}.", cached, e.toString(), destination)
				}
			}
			return
		}

		try {
			withEntryLock(sharedCacheDir, sha256Checksum, logger) {
				if (isValidEntry(cached, sha256Checksum)) {
					logger.info("External asset cache hit: {} (sha256 {}), not downloading.", destination.name, sha256Checksum)
				} else {
					if (cached.exists()) {
						logger.quiet("Cached file {} is corrupt or unreadable. Deleting it.", cached)
						cached.deleteRecursively()
					}
					logger.quiet("External asset cache miss: downloading {} to {}.", url, cached)
					download(url, cached, sha256Checksum, logger, cacheWrite = true)
				}
			}
		} catch (e: CacheUnavailableException) {
			logger.warn("External asset cache {} is unusable ({}); not using it.", sharedCacheDir, e.message)
			downloadFile(url, destination, sha256Checksum, logger)
			return
		}

		// Accepted: a rare race with another build pruning an entry over 30 days stale can fail this build once; a rerun succeeds.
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
				beforeCopyHook?.invoke()
				Files.copy(cached.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
			} catch (e: NoSuchFileException) {
				// The entry vanished between the check and the copy (pruned by another build): fetch it again once.
				logger.warn("Cache entry {} disappeared; downloading again.", cached)
				try {
					withEntryLock(sharedCacheDir, sha256Checksum, logger) {
						if (!isValidEntry(cached, sha256Checksum)) {
							download(url, cached, sha256Checksum, logger, cacheWrite = true)
						}
					}
				} catch (u: CacheUnavailableException) {
					logger.warn("External asset cache {} is unusable ({}); not using it.", sharedCacheDir, u.message)
					downloadFile(url, destination, sha256Checksum, logger)
					return
				}
				Files.copy(cached.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
			moveAtomically(tmp, destination)
		} finally {
			tmp.delete()
		}
	}

	/**
	 * Runs [pruneCache] once per JVM. Call it only when no more [downloadFileCached] calls can follow in this build:
	 * an entry requested after the prune may already be gone, which fails an offline build.
	 */
	internal fun pruneCacheOnce(
		sharedCacheDir: File,
		logger: Logger,
	) {
		if (pruned.compareAndSet(false, true)) {
			runCatching { pruneCache(sharedCacheDir, requested, logger) }
				.onFailure { logger.warn("Unable to prune the external asset cache {}.", sharedCacheDir, it) }
		}
	}

	/** False also when [cached] cannot be read, so callers replace it or fall back instead of failing the build. */
	private fun isValidEntry(
		cached: File,
		sha256Checksum: String,
	): Boolean =
		try {
			cached.isFile && MessageDigest.getInstance("SHA-256").sha256(cached) == sha256Checksum
		} catch (e: IOException) {
			false
		}

	private fun lockFileFor(
		cacheRoot: File,
		name: String,
	) = File(cacheRoot, name + LOCK_SUFFIX)

	/**
	 * Polls [attempt] every [LOCK_POLL_MILLIS] until it returns non-null or [deadline] (a [System.nanoTime] value)
	 * passes, in which case it returns null.
	 */
	private fun <T : Any> pollUntil(
		deadline: Long,
		attempt: () -> T?,
	): T? {
		while (true) {
			attempt()?.let { return it }
			val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
			if (remaining <= 0) return null
			Thread.sleep(minOf(LOCK_POLL_MILLIS, remaining))
		}
	}

	/** The retained channel for [key] if there is one, else a new one. */
	private fun openLockChannel(
		key: String,
		lockFile: File,
	): FileChannel =
		retainedChannels[key]
			?: FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)

	/** Closes [channel] unless it is in [retainedChannels]; see there for why a retained one stays open. */
	private fun closeUnlessRetained(
		key: String,
		channel: FileChannel?,
	) {
		if (channel != null && retainedChannels[key] !== channel) runCatching { channel.close() }
	}

	/**
	 * Runs [action] holding the in-JVM lock and then an exclusive file lock for the cache entry [sha256Checksum]
	 * under [cacheRoot]. Waits at most [lockWaitMillis] for each, then goes on without it. Without the in-JVM
	 * lock no channel is opened at all, because closing a second channel on the lock file would release the file
	 * lock another thread of this JVM holds. If the file lock is already held in this JVM through another
	 * classloader's copy of this class, [action] runs without the file lock and the channel stays open (see
	 * [retainedChannels]). Throws [CacheUnavailableException] if the entry directory or lock file cannot be
	 * created, opened or locked, or the lock file is a symbolic link; exceptions from [action] are not wrapped.
	 */
	private fun <T> withEntryLock(
		cacheRoot: File,
		sha256Checksum: String,
		logger: Logger,
		action: () -> T,
	): T {
		val entryDir = File(cacheRoot, sha256Checksum)
		val lockFile = lockFileFor(cacheRoot, sha256Checksum)
		var key = ""
		val jvmLock =
			try {
				if (Files.isSymbolicLink(lockFile.toPath())) {
					throw IOException("Lock file $lockFile is a symbolic link")
				}
				if (!entryDir.isDirectory && !entryDir.mkdirs() && !entryDir.isDirectory) {
					throw IOException("Unable to create directory $entryDir")
				}
				key = lockFile.canonicalPath
				entryLocks.computeIfAbsent(key) { ReentrantLock() }
			} catch (e: IOException) {
				throw CacheUnavailableException(e)
			}

		val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lockWaitMillis)
		if (pollUntil(deadline) { if (jvmLock.tryLock()) true else null } == null) {
			logger.warn("Timed out waiting for the in-process lock of {}; continuing without it.", lockFile)
			return action()
		}
		try {
			var channel: FileChannel? = null
			var fileLock: FileLock? = null
			var overlapping = false
			try {
				try {
					val opened = openLockChannel(key, lockFile)
					channel = opened
					fileLock = pollUntil(deadline) { opened.tryLock() }
				} catch (e: OverlappingFileLockException) {
					overlapping = true
					retainedChannels.putIfAbsent(key, channel!!)
					logger.warn("The file lock {} is already held in this JVM; continuing without it.", lockFile)
				} catch (e: IOException) {
					throw CacheUnavailableException(e)
				}
				if (fileLock == null && !overlapping) {
					logger.warn("Timed out waiting for the file lock {}; continuing without it.", lockFile)
				}
				return action()
			} finally {
				runCatching { fileLock?.release() }
				closeUnlessRetained(key, channel)
			}
		} finally {
			jvmLock.unlock()
		}
	}

	/**
	 * Delete entries under [cacheRoot] whose modification time is older than [CACHE_RETENTION_DAYS], except
	 * those named in [keep] or locked by another thread or build, and delete `*.tmp` files older than an hour,
	 * at the root and inside entries. An entry is only changed while this holds its lock (`<name>.lock` beside
	 * the entry, taken without waiting; the entry is skipped if it is held), and its age is checked again once
	 * the lock is held. Lock files are never deleted and only directories count as entries. Nothing is done if
	 * [cacheRoot] is a symbolic link; other symbolic links are never followed. Failures only warn, since another
	 * build may be using or deleting the same entry.
	 */
	internal fun pruneCache(
		cacheRoot: File,
		keep: Set<String>,
		logger: Logger,
		now: Long = System.currentTimeMillis(),
	) {
		if (Files.isSymbolicLink(cacheRoot.toPath())) {
			logger.warn("Not pruning the external asset cache {}: it is a symbolic link.", cacheRoot)
			return
		}
		val entryCutoff = now - TimeUnit.DAYS.toMillis(CACHE_RETENTION_DAYS)
		val tmpCutoff = now - TimeUnit.HOURS.toMillis(STALE_TMP_HOURS)

		fun staleTmps(dir: File): List<File> =
			dir
				.listFiles { f ->
					f.name.endsWith(".tmp") && !Files.isSymbolicLink(f.toPath()) && f.isFile && f.lastModified() < tmpCutoff
				}?.toList() ?: emptyList()

		fun deleteStaleTmp(dir: File) {
			staleTmps(dir).forEach { if (!it.delete() && it.exists()) logger.warn("Unable to delete stale temp file {}.", it) }
		}

		fun isStale(entry: File) = entry.name !in keep && entry.lastModified() < entryCutoff

		deleteStaleTmp(cacheRoot)
		for (entry in cacheRoot.listFiles { f -> f.isDirectory && !Files.isSymbolicLink(f.toPath()) } ?: return) {
			if (!isStale(entry) && staleTmps(entry).isEmpty()) continue
			withPruneLock(cacheRoot, entry, logger) {
				pruneRecheckHook?.invoke(entry)
				if (isStale(entry)) {
					logger.quiet("Deleting unused external asset cache entry {}.", entry)
					deleteTreeWithoutFollowingLinks(entry.toPath())
				} else {
					deleteStaleTmp(entry)
				}
			}
		}
	}

	/**
	 * Runs [action] while holding the in-JVM lock and the file lock of [entry], both taken without waiting.
	 * Skips the entry if either is held, or if this JVM already holds the file lock through another classloader's
	 * copy of this class. The channel is opened only after the in-JVM lock is ours: closing a second channel on a
	 * lock file this JVM already holds would release the other holder's file lock. For the same reason a channel
	 * that hit [OverlappingFileLockException] is retained, not closed (see [retainedChannels]).
	 */
	private fun withPruneLock(
		cacheRoot: File,
		entry: File,
		logger: Logger,
		action: () -> Unit,
	) {
		val lockFile = lockFileFor(cacheRoot, entry.name)
		try {
			if (Files.isSymbolicLink(lockFile.toPath())) {
				logger.warn("Skipping external asset cache entry {}: its lock file is a symbolic link.", entry)
				return
			}
			val key = lockFile.canonicalPath
			val jvmLock = entryLocks.computeIfAbsent(key) { ReentrantLock() }
			if (!jvmLock.tryLock()) {
				logger.quiet("Skipping external asset cache entry {}: in use.", entry)
				return
			}
			var channel: FileChannel? = null
			try {
				val opened = openLockChannel(key, lockFile)
				channel = opened
				val fileLock =
					try {
						opened.tryLock()
					} catch (e: OverlappingFileLockException) {
						// Held through another classloader's copy of this class: in use. Do not close the channel.
						retainedChannels.putIfAbsent(key, opened)
						null
					}
				if (fileLock == null) {
					logger.quiet("Skipping external asset cache entry {}: in use.", entry)
					return
				}
				try {
					action()
				} finally {
					runCatching { fileLock.release() }
				}
			} finally {
				closeUnlessRetained(key, channel)
				jvmLock.unlock()
			}
		} catch (e: IOException) {
			logger.warn("Unable to clean cache entry {}; it may be in use.", entry, e)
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
					exc: IOException?,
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
	 * the whole download once on an [IOException] (not on a checksum mismatch); each attempt uses a
	 * fresh temp file. See [connectTimeoutMillis] for what the timeouts do and do not cover.
	 *
	 * With [cacheWrite], a local failure to write into the cache entry (create its directory or a temp file, or
	 * move the file into place) is a [CacheUnavailableException] and is not retried, so the caller falls back to
	 * the destination. Network failures and checksum mismatches are unchanged.
	 */
	private fun download(
		url: URL,
		target: File,
		sha256Checksum: String,
		logger: Logger,
		cacheWrite: Boolean = false,
	) {
		try {
			downloadOnce(url, target, sha256Checksum, logger, cacheWrite)
		} catch (e: CacheUnavailableException) {
			throw e
		} catch (e: IOException) {
			logger.warn("Download of {} failed ({}); retrying once.", url, e.toString())
			downloadOnce(url, target, sha256Checksum, logger, cacheWrite)
		}
	}

	private fun downloadOnce(
		url: URL,
		target: File,
		sha256Checksum: String,
		logger: Logger,
		cacheWrite: Boolean,
	) {
		val dir = target.parentFile!!
		if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
			val message = "Unable to create directory $dir"
			throw if (cacheWrite) CacheUnavailableException(IOException(message)) else GradleException(message)
		}

		val digest = MessageDigest.getInstance("SHA-256")
		val tmp =
			try {
				File.createTempFile(tempPrefix(target), ".tmp", dir)
			} catch (e: IOException) {
				throw if (cacheWrite) CacheUnavailableException(e) else e
			}
		var connection: URLConnection? = null
		try {
			val opened: URLConnection = url.openConnection()
			connection = opened
			(opened as? HttpURLConnection)?.instanceFollowRedirects = true
			opened.connectTimeout = connectTimeoutMillis
			opened.readTimeout = readTimeoutMillis

			DigestInputStream(opened.getInputStream(), digest).use { input ->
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

			try {
				moveAtomically(tmp, target)
			} catch (e: IOException) {
				throw if (cacheWrite) CacheUnavailableException(e) else e
			}
		} finally {
			(connection as? HttpURLConnection)?.disconnect()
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
