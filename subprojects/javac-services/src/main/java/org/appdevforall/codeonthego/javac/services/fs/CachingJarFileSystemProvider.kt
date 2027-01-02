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

package org.appdevforall.codeonthego.javac.services.fs

import com.itsaky.androidide.zipfs2.JarFileSystemProvider
import com.itsaky.androidide.zipfs2.ZipFileSystem
import com.itsaky.androidide.zipfs2.listing.JarListing
import com.itsaky.androidide.zipfs2.listing.JarListingCache
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileSystem
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.pathString

/**
 * An implementation of [JarFileSystemProvider] that caches the created [CachedJarFileSystem] so
 * that it can be (re)used in multiple compilations.
 *
 * Every open checks the JAR against [JarListingCache.SHARED]; when the JAR changed on disk, a new
 * file system is opened on the new listing. The superseded one is retired, not closed: javac's
 * archive containers keep the file system they opened until their file manager is closed, and a
 * closed one throws an unchecked `ClosedFileSystemException` from `Files.exists`. The language
 * server takes retired and cached file systems out with [detachForPaths] and closes them with
 * [closeAll] once the file managers that may read them are closed; [clearCache] and
 * [closeRetired] close at once.
 *
 * @author Akash Yadav
 */
object CachingJarFileSystemProvider : JarFileSystemProvider() {
	private val cachedFs = ConcurrentHashMap<String, CachedJarFileSystem>()
	private val retired = ConcurrentLinkedQueue<CachedJarFileSystem>()

	private val log = LoggerFactory.getLogger(CachingJarFileSystemProvider::class.java)

	init {
		/*
		 * Runs while the listing cache holds that JAR's lock. createFs never calls the cache from
		 * inside a map operation, and this listener only touches the map, so the two locks are
		 * always taken in the order cache lock -> map bin.
		 */
		JarListingCache.SHARED.addListener { path -> cachedFs.remove(keyOf(path))?.let(retired::add) }
	}

	/*
	 * A cached file system is stale once the listing cache drops its listing.
	 * The map is read before that lookup, so a mismatch proves the cached one was superseded, never
	 * that a racing caller published a newer one. A caller that loses the publish race closes its
	 * own unseen file system and re-checks the winner on the next round.
	 */
	override fun createFs(
		path: Path,
		env: MutableMap<String, *>?,
	): ZipFileSystem {
		val key = keyOf(path)
		repeat(3) {
			val cached = cachedFs[key]
			val listing = currentListing(path)
			if (cached != null) {
				// The map is checked again because a cleared cache can return the same listing afterwards.
				if (cached.listing === listing && cachedFs[key] === cached) {
					return cached
				}
				if (cachedFs.remove(key, cached)) {
					retired.add(cached)
				}
			}
			val opened = openBound(path, listing)
			if (cachedFs.putIfAbsent(key, opened) == null) {
				return opened
			}
			closeFs(opened)
		}
		throw IOException("JAR kept changing on disk while it was being opened: $path")
	}

	/*
	 * The channel must read the file the listing describes. Opening it between two lookups that
	 * return the same listing shows the path still matched the listing after the channel opened. A
	 * JAR replaced in between yields a new listing, and the open is retried once against it.
	 */
	private fun openBound(
		path: Path,
		first: JarListing,
	): CachedJarFileSystem {
		var listing = first
		repeat(2) {
			val channel = Files.newByteChannel(path, StandardOpenOption.READ)
			val current =
				try {
					currentListing(path)
				} catch (e: Throwable) {
					channel.close()
					throw e
				}
			if (current === listing) {
				return CachedJarFileSystem(this, path, listing, channel)
			}
			channel.close()
			listing = current
		}
		throw IOException("JAR changed on disk while it was being opened: $path")
	}

	private fun currentListing(path: Path): JarListing =
		try {
			JarListingCache.SHARED.get(path)
		} catch (e: NoSuchFileException) {
			throw FileSystemNotFoundException(path.toString()).apply { initCause(e) }
		}

	private fun keyOf(path: Path): String = path.toAbsolutePath().normalize().pathString

	fun newFileSystem(path: Path): FileSystem? = newFileSystem(path, mutableMapOf<String, Any>())

	/** Closes every cached and retired file system. */
	fun clearCache() {
		cachedFs.values.forEach(this::closeFs)
		cachedFs.clear()
		closeRetired()
	}

	/** Closes the file systems superseded by a newer listing of their JAR; call only once no file manager holds them. */
	fun closeRetired() {
		while (true) {
			closeFs(retired.poll() ?: return)
		}
	}

	/**
	 * Takes the cached file systems whose path matches [predicate], and every retired one, out of
	 * this provider without closing them, so the next open of those JARs gets a fresh file system.
	 * A file manager that is still compiling keeps reading the detached ones; close them with
	 * [closeAll] once no file manager can.
	 */
	fun detachForPaths(predicate: (String) -> Boolean): List<CachedJarFileSystem> {
		val detached = mutableListOf<CachedJarFileSystem>()
		for (key in cachedFs.keys.filter(predicate)) {
			cachedFs.remove(key)?.let(detached::add)
		}
		while (true) {
			detached.add(retired.poll() ?: break)
		}
		return detached
	}

	/** [detachForPaths] for every cached file system. */
	fun detachAll(): List<CachedJarFileSystem> = detachForPaths { true }

	/** Closes file systems taken out by [detachForPaths], logging instead of throwing. */
	fun closeAll(fileSystems: Collection<CachedJarFileSystem>) = fileSystems.forEach(this::closeFs)

	fun clearCaches(predicate: (Path) -> Boolean) = clearCachesForPaths { predicate(Paths.get(it)) }

	fun clearCachesForPaths(predicate: (String) -> Boolean) {
		val toRemove =
			this.cachedFs.keys.mapNotNull {
				return@mapNotNull if (predicate(it)) {
					it
				} else {
					null
				}
			}

		if (toRemove.isNotEmpty()) {
			toRemove.forEach(this::clearCache)
		}
	}

	fun clearCache(path: Path) {
		clearCache(keyOf(path))
	}

	fun clearCache(path: String) {
		val fs = cachedFs.remove(path)
		if (fs != null) {
			log.debug("Clearing cached JAR file system for path: {}", path)
			closeFs(fs)
		}
	}

	private fun closeFs(fs: CachedJarFileSystem) {
		try {
			fs.doClose()
		} catch (err: Throwable) {
			log.error("Failed to close cached zip file system: {}", fs, err)
		}
	}
}
