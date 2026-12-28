package org.appdevforall.codeonthego.utils

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Copies the project in [source] to the new folder [target], without the IDE's cache folders at its
 * top level; links are copied as links.
 *
 * Throws [java.nio.file.FileAlreadyExistsException] when [target] exists, and removes the partial
 * copy when any other part of the copy fails.
 */
fun duplicateProjectDirectory(
	source: File,
	target: File,
) {
	val from = source.toPath()
	val to = target.toPath()
	val ideCacheDirs =
		listOf(SharedEnvironment.PROJECT_CACHE_DIR_NAME, SharedEnvironment.LEGACY_PROJECT_CACHE_DIR_NAME).map(from::resolve)
	Files.createDirectory(to)
	var copied = false
	try {
		Files.walkFileTree(
			from,
			object : SimpleFileVisitor<Path>() {
				override fun preVisitDirectory(
					dir: Path,
					attrs: BasicFileAttributes,
				): FileVisitResult {
					if (dir in ideCacheDirs) return FileVisitResult.SKIP_SUBTREE
					if (dir != from) Files.createDirectory(to.resolve(from.relativize(dir)))
					return FileVisitResult.CONTINUE
				}

				override fun visitFile(
					file: Path,
					attrs: BasicFileAttributes,
				): FileVisitResult {
					Files.copy(file, to.resolve(from.relativize(file)), LinkOption.NOFOLLOW_LINKS)
					return FileVisitResult.CONTINUE
				}
			},
		)
		copied = true
	} finally {
		if (!copied) FileUtils.delete(target)
	}
}
