package org.appdevforall.codeonthego.tooling.impl.progress

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Library transforms finished since this counter was created, counted by the entries Gradle adds to
 * its transform caches, `<caches>/<Gradle version>/transforms/<hash>` (ADFA-7442). Gradle before 8.8
 * kept one cache shared by every version instead, `<caches>/transforms-<N>/<hash>`.
 *
 * Gradle reports only planned transforms as progress events. The library transforms of a sync or a
 * build run immediately, so no progress listener sees them; each one leaves a cache entry instead.
 *
 * An accepted limit: the caches belong to the whole Gradle user home, not to one run, so another
 * build that shares it at the same time (a `./gradlew` in CoGo's terminal during an IDE sync) adds
 * its transforms to this count, to the progress shown and to the total the app saves afterwards.
 * The app can't tell such a build apart: the daemons it is told about (`onGradleDaemonStarted`)
 * are only the ones the Tooling API started, never a terminal build's.
 */
internal class TransformCacheCounter(
	private val cachesDir: File,
	private val entryCount: (File) -> Long = ::transformCacheEntryCount,
) {
	private val baseline = total()

	/** Never below zero: Gradle's cache cleanup can remove old entries while a run adds new ones. */
	fun added(): Int = (total() - baseline).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

	// Every version's cache: a project's wrapper can select a Gradle other than the bundled one.
	// Every build sharing this Gradle user home adds to it, not only this run (see the class KDoc).
	private fun total(): Long =
		cachesDir.listFiles()?.sumOf { dir ->
			val transforms = if (SHARED_CACHE.matches(dir.name)) dir else File(dir, "transforms")
			if (transforms.isDirectory) entryCount(transforms) else 0L
		} ?: 0L

	companion object {
		/** The shared cache of Gradle 3.5 to 8.7: transforms-1 to transforms-4 (Gradle's CacheLayout.TRANSFORMS). */
		private val SHARED_CACHE = Regex("transforms-[0-9]+")

		/** Counts from now in the caches of the Gradle user home this process's builds use, including other builds' transforms. */
		fun forThisProcess(): TransformCacheCounter = TransformCacheCounter(File(gradleUserHome(), "caches"))

		/** The Tooling API's own lookup order, so this is the home its daemons use. */
		private fun gradleUserHome(): File =
			System.getProperty("gradle.user.home")?.takeIf(String::isNotBlank)?.let(::File)
				?: System.getenv("GRADLE_USER_HOME")?.takeIf(String::isNotBlank)?.let(::File)
				?: File(System.getProperty("user.home"), ".gradle")
	}
}

/**
 * The entries of a transform cache, which are all directories. On ext4 and f2fs a directory's link
 * count is 2 plus its subdirectories, so one stat answers without reading about 3,000 names twice a
 * second; a file system that keeps no such count (btrfs, FUSE) reports 1, and gets a listing.
 */
internal fun transformCacheEntryCount(
	dir: File,
	linkCount: (Path) -> Long = ::directoryLinkCount,
): Long {
	val links = linkCount(dir.toPath())
	return if (links >= 2) links - 2 else dir.list()?.size?.toLong() ?: 0L
}

/** 0 when the file system or the JDK can't say. */
private fun directoryLinkCount(path: Path): Long =
	try {
		(Files.getAttribute(path, "unix:nlink") as Number).toLong()
	} catch (err: UnsupportedOperationException) {
		0L
	} catch (err: IllegalArgumentException) {
		0L
	} catch (err: IOException) {
		0L
	}
