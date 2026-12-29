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
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

/**
 * Deletes for Instant Wipe (ADFA-6510), the user's own files first.
 *
 * Nothing is overwritten first. On flash storage an overwrite lands on other blocks: it only made the
 * wipe slower. What a delete leaves there stays under Android's own storage encryption, whose keys are
 * the phone's: the wipe cannot delete them.
 */
object SecureShredder {
	/** Deletes [file]. A file already gone counts as deleted. Never throws; returns whether it is gone. */
	fun shredFile(file: File): Boolean = runCatching { !file.exists() || file.delete() || !file.exists() }.getOrDefault(false)

	/**
	 * Deletes a file or a directory tree, every file before the folders that held them, and returns the
	 * number of files deleted (folders are not counted).
	 *
	 * The folders for which [isCacheDir] is true, regenerable output such as a project's `build`, go
	 * last, after everything else under [root]: they are the biggest trees and the least the user's, and
	 * on shared storage each file takes a round trip through Android's storage layer (FUSE), so the
	 * user's own files would otherwise wait minutes behind them. [isCacheDir] may look at a directory's
	 * siblings, so it is asked about every entry of a directory before any of them is deleted.
	 * [beforeCaches] runs once the rest is gone and before the caches go: the wipe deletes there, in a few
	 * calls, what shared storage's index holds of them ([MediaIndex]).
	 */
	fun shredTree(
		root: File,
		isCacheDir: (File) -> Boolean = { false },
		beforeCaches: () -> Unit = {},
	): Int = shredTreeWith(root, isCacheDir, beforeCaches, ::deleteTree)

	/**
	 * [shredTree] with [deleteCache] in place of [deleteTree] for the cache directories. A test watches it,
	 * and passes it last, outside the parentheses.
	 */
	internal fun shredTreeWith(
		root: File,
		isCacheDir: (File) -> Boolean,
		beforeCaches: () -> Unit = {},
		deleteCache: (File) -> Unit,
	): Int {
		if (isRealDir(root) && isCacheDir(root)) {
			runCatching(beforeCaches)
			deleteCache(root)
			return 0
		}
		val caches = mutableListOf<File>()
		val count = shredEntry(root, isCacheDir, caches)
		if (caches.isNotEmpty()) runCatching(beforeCaches)
		caches.forEach { runCatching { deleteCache(it) } }
		// The folders that held them, which could not go while they did.
		if (caches.isNotEmpty()) deleteTree(root)
		return count
	}

	/** [shredTree] for an entry already found not to be a cache directory; the caches found go in [caches]. */
	private fun shredEntry(
		entry: File,
		isCacheDir: (File) -> Boolean,
		caches: MutableList<File>,
	): Int {
		// A link is removed, never followed: what it points to may be outside the wipe.
		if (Files.isSymbolicLink(entry.toPath())) {
			entry.delete()
			return 0
		}
		if (!entry.exists()) return 0
		if (!entry.isDirectory) return if (shredFile(entry)) 1 else 0
		openUp(entry)
		// Sort out the cache directories before deleting anything here: the Gradle script beside a build
		// directory, which tells it is Gradle's, would otherwise be gone if it came first in the listing.
		val (found, rest) = listEntries(entry).orEmpty().partition { isRealDir(it) && isCacheDir(it) }
		caches += found
		var count = 0
		// An entry that fails in any way (a name java.nio cannot take) is deleted as it can be, a folder
		// only if empty; the rest go on.
		rest.forEach { child ->
			count +=
				runCatching { shredEntry(child, isCacheDir, caches) }.getOrElse {
					child.delete()
					0
				}
		}
		entry.delete()
		return count
	}

	/**
	 * Lets the owner list and empty [dir]: a read-only folder, such as Go's module cache (0555), keeps
	 * what is in it from being deleted. The app owns everything it wipes, so it may change the mode. Only a
	 * folder its owner cannot use is changed: on shared storage each change is three round trips through
	 * Android's storage layer (FUSE), and nearly every folder there is open already.
	 */
	internal fun openUp(dir: File): Boolean {
		val open =
			runCatching { Files.getPosixFilePermissions(dir.toPath(), LinkOption.NOFOLLOW_LINKS).containsAll(OWNER_ALL) }
				.getOrDefault(false)
		return open || runCatching { changeMode(dir) }.getOrDefault(false)
	}

	private val OWNER_ALL = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)

	/** Gives [dir]'s owner read, write and search. A test replaces it, to count the changes. */
	@Volatile
	internal var changeMode: (File) -> Boolean = { dir ->
		dir.setReadable(true, true) && dir.setWritable(true, true) && dir.setExecutable(true, true)
	}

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
					// visits it. Opened up, it is deleted on its own; one still unreadable (another owner, a rule
					// of the storage layer) is not walked again, which would never end.
					override fun visitFileFailed(
						file: Path,
						exc: IOException,
					): FileVisitResult {
						val folder = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
						if (folder && !Files.isReadable(file) && openUp(file.toFile()) && Files.isReadable(file)) {
							deleteTree(file.toFile())
						}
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
