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

package org.appdevforall.codeonthego.security

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.Random

/**
 * Best-effort overwrite-then-delete for Instant Wipe (ADFA-6510).
 *
 * Caveat: an overwrite-in-place is NOT a guaranteed physical erase on flash storage with a
 * flash-translation layer / wear-levelling, and even less on emulated external storage -- the new
 * bytes may land on different physical blocks. This raises the bar over a plain delete but must not
 * be described to users as a "secure erase". The real protections are deletion plus the app no longer
 * exposing the data (FLAG_SECURE, no backup). Reserve this routine for small, sensitive files
 * (source, the Recents DB); bulk regenerable caches are faster to plain-delete.
 */
object SecureShredder {
	private const val CHUNK_SIZE = 4096

	/**
	 * Overwrites [file]'s bytes with random data, fsyncs, truncates to zero, then deletes it.
	 * A non-existent file counts as already shredded. Never throws; returns whether the file is gone.
	 *
	 * @param random source of overwrite bytes; defaults to [SecureRandom]. Injectable for tests.
	 */
	fun shredFile(
		file: File,
		random: Random = SecureRandom(),
	): Boolean {
		if (!file.exists()) return true
		runCatching {
			// A read-only file (Git makes its objects so) is overwritten too: the app owns it.
			file.setWritable(true, true)
			// "rw", not "rws": "rws" syncs every 4 KiB write. The one sync() below, before the truncate,
			// puts the overwrite on disk just as well.
			RandomAccessFile(file, "rw").use { raf ->
				var remaining = raf.length()
				val buffer = ByteArray(CHUNK_SIZE)
				raf.seek(0)
				while (remaining > 0) {
					val n = minOf(remaining, CHUNK_SIZE.toLong()).toInt()
					random.nextBytes(buffer)
					raf.write(buffer, 0, n)
					remaining -= n
				}
				raf.fd.sync()
				raf.setLength(0)
			}
		}
		// Delete regardless: even if the overwrite failed partway, removal is still the priority.
		return file.delete() || !file.exists()
	}

	/**
	 * Depth-first shred of a file or directory tree: shreds every file, then removes the emptied
	 * directories. Returns the number of files shredded (directories are not counted).
	 *
	 * A directory for which [isCacheDir] is true is **fast plain-deleted** instead of shredded -- for
	 * regenerable caches (build output, Gradle caches) that hold no user secrets, so overwriting them
	 * would only cost time and defeat an "instant" wipe. [isCacheDir] may look at a directory's
	 * siblings, so it is asked about every entry of a directory before any of them is shredded.
	 */
	fun shredTree(
		root: File,
		random: Random = SecureRandom(),
		isCacheDir: (File) -> Boolean = { false },
	): Int {
		if (isRealDir(root) && isCacheDir(root)) {
			deleteTree(root)
			return 0
		}
		return shredEntry(root, random, isCacheDir)
	}

	/** [shredTree] for an entry already found not to be a cache directory. */
	private fun shredEntry(
		entry: File,
		random: Random,
		isCacheDir: (File) -> Boolean,
	): Int {
		// A link is removed, never followed: what it points to may be outside the wipe, and shredding
		// through it would overwrite that.
		if (Files.isSymbolicLink(entry.toPath())) {
			entry.delete()
			return 0
		}
		if (!entry.exists()) return 0
		if (!entry.isDirectory) return if (shredFile(entry, random)) 1 else 0
		openUp(entry)
		// Sort out the cache directories before shredding anything here: the Gradle script beside a build
		// directory, which tells it is Gradle's, would otherwise be gone if it came first in the listing.
		val (caches, rest) = listEntries(entry).orEmpty().partition { isRealDir(it) && isCacheDir(it) }
		caches.forEach { deleteTree(it) }
		var count = 0
		// An entry that fails in any way (a name java.nio cannot take) is deleted as it can be, a folder
		// only if empty; the rest go on.
		rest.forEach { child ->
			count +=
				runCatching { shredEntry(child, random, isCacheDir) }.getOrElse {
					child.delete()
					0
				}
		}
		entry.delete()
		return count
	}

	/**
	 * Lets the owner list and empty [dir]: a read-only folder, such as Go's module cache (0555), keeps
	 * what is in it from being deleted. The app owns everything it wipes, so it may change the mode.
	 */
	private fun openUp(dir: File): Boolean =
		runCatching {
			dir.setReadable(true, true) && dir.setWritable(true, true) && dir.setExecutable(true, true)
		}.getOrDefault(false)

	internal fun isRealDir(file: File): Boolean {
		val link = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)
		return !link && file.isDirectory
	}

	/** Lists a directory's entries. The order depends on the file system; tests replace this to fix it. */
	@Volatile
	internal var listEntries: (File) -> Array<File>? = { it.listFiles() }

	/**
	 * Plain-deletes [root] and everything under it without following a symbolic link: a link is
	 * removed, not what it points to, which may be outside the wipe. A build can leave links in its
	 * output (ADFA-4930), and `File.deleteRecursively` follows a link to a folder. Never throws.
	 *
	 * @return whether nothing is left at [root].
	 */
	fun deleteTree(root: File): Boolean {
		val path = root.toPath()
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
		runCatching {
			Files.walkFileTree(
				path,
				object : SimpleFileVisitor<Path>() {
					override fun preVisitDirectory(
						dir: Path,
						attrs: BasicFileAttributes,
					): FileVisitResult {
						openUp(dir.toFile())
						return FileVisitResult.CONTINUE
					}

					override fun visitFile(
						file: Path,
						attrs: BasicFileAttributes,
					): FileVisitResult = deleteAndContinue(file)

					// A folder the owner could not list is opened only here: the walk lists a folder before it
					// visits it. Opened up, it is deleted on its own.
					override fun visitFileFailed(
						file: Path,
						exc: IOException,
					): FileVisitResult {
						val folder = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
						if (folder && !Files.isReadable(file) && openUp(file.toFile())) deleteTree(file.toFile())
						return deleteAndContinue(file)
					}

					override fun postVisitDirectory(
						dir: Path,
						exc: IOException?,
					): FileVisitResult = deleteAndContinue(dir)
				},
			)
		}
		return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
	}

	private fun deleteAndContinue(path: Path): FileVisitResult {
		runCatching { Files.deleteIfExists(path) }
		return FileVisitResult.CONTINUE
	}
}
