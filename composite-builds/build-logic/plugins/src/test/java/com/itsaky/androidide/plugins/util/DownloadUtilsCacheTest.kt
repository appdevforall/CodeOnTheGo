package com.itsaky.androidide.plugins.util

import com.google.common.truth.Truth.assertThat
import org.gradle.api.GradleException
import org.gradle.api.logging.Logging
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

class DownloadUtilsCacheTest {
	@get:Rule
	val tmp = TemporaryFolder()

	@Before
	fun resetPruneGuard() = DownloadUtils.resetPruneGuardForTests()

	private val logger = Logging.getLogger(DownloadUtilsCacheTest::class.java)
	private val content = "jar-bytes".toByteArray()
	private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

	private fun source(name: String = "source.jar"): URL =
		tmp
			.newFile(name)
			.apply { writeBytes(content) }
			.toURI()
			.toURL()

	private fun missingUrl(): URL = File(tmp.root, "does-not-exist.jar").toURI().toURL()

	@Test
	fun missDownloadsAndFillsCacheAndDestination() {
		val cache = tmp.newFolder("cache")
		val dest = File(tmp.newFolder("build"), "x.jar")
		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)
		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
	}

	@Test
	fun hitDoesNotDownloadAndRestoresDestination() {
		val cache = tmp.newFolder("cache")
		File(cache, "$sha/x.jar").apply { parentFile.mkdirs() }.writeBytes(content)
		val dest = File(tmp.newFolder("build"), "x.jar")
		// An unreachable URL proves no download is attempted.
		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)
		assertThat(dest.readBytes()).isEqualTo(content)
	}

	@Test
	fun corruptCacheEntryIsRedownloaded() {
		val cache = tmp.newFolder("cache")
		File(cache, "$sha/x.jar").apply { parentFile.mkdirs() }.writeText("corrupt")
		val dest = File(tmp.newFolder("build"), "x.jar")
		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)
		assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
		assertThat(dest.readBytes()).isEqualTo(content)
	}

	@Test
	fun checksumMismatchOnDownloadFailsAndCachesNothing() {
		val cache = tmp.newFolder("cache")
		val dest = File(tmp.newFolder("build"), "x.jar")
		val wrong = "0".repeat(64)
		assertThrows(GradleException::class.java) {
			DownloadUtils.downloadFileCached(source(), dest, wrong, cache, logger)
		}
		assertThat(dest.exists()).isFalse()
		assertThat(File(cache, "$wrong").listFiles()?.toList() ?: emptyList<File>()).isEmpty()
	}

	@Test
	fun hitReplacesDestinationWithWrongContent() {
		val cache = tmp.newFolder("cache")
		File(cache, "$sha/x.jar").apply { parentFile.mkdirs() }.writeBytes(content)
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeText("stale") }
		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)
		assertThat(dest.readBytes()).isEqualTo(content)
	}

	@Test
	fun destinationThatIsADirectoryIsReplacedByFile() {
		val cache = tmp.newFolder("cache")
		val dest =
			File(tmp.newFolder("build"), "x.jar").apply {
				mkdirs()
				File(this, "inner").writeText("x")
			}
		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)
		assertThat(dest.isFile).isTrue()
		assertThat(dest.readBytes()).isEqualTo(content)
	}

	@Test
	fun downloadFileMissDownloadsAndReplacesWrongContent() {
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeText("stale") }
		DownloadUtils.downloadFile(source(), dest, sha, logger)
		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(dest.parentFile.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	@Test
	fun downloadFileChecksumMismatchFailsAndLeavesNoFile() {
		val dest = File(tmp.newFolder("build"), "x.jar")
		assertThrows(GradleException::class.java) {
			DownloadUtils.downloadFile(source(), dest, "0".repeat(64), logger)
		}
		assertThat(dest.parentFile.listFiles()!!.toList()).isEmpty()
	}

	private val day = 24L * 60 * 60 * 1000

	@Test
	fun pruneDeletesOldEntriesKeepsRecentAndInUse() {
		val cache = tmp.newFolder("cache")
		val now = System.currentTimeMillis()

		fun entry(name: String) =
			File(cache, name).apply {
				mkdirs()
				File(this, "x.jar").writeText(name)
			}
		val old = entry("old").also { it.setLastModified(now - 31 * day) }
		val inUse = entry("inuse").also { it.setLastModified(now - 40 * day) }
		val recent = entry("recent")
		val staleTmp =
			File(recent, "x.jar.tmp").apply {
				writeText("t")
				setLastModified(now - 2 * 60 * 60 * 1000)
			}
		val freshTmp = File(recent, "y.jar.tmp").apply { writeText("t") }
		val staleRootTmp =
			File(cache, "z.jar.tmp").apply {
				writeText("t")
				setLastModified(now - 2 * 60 * 60 * 1000)
			}
		// Set last, so this is the state the prune sees.
		recent.setLastModified(now - 5 * day)

		DownloadUtils.pruneCache(cache, keep = setOf("inuse"), logger = logger, now = now)

		assertThat(old.exists()).isFalse()
		assertThat(recent.exists()).isTrue()
		assertThat(inUse.exists()).isTrue()
		assertThat(staleTmp.exists()).isFalse()
		assertThat(freshTmp.exists()).isTrue()
		assertThat(staleRootTmp.exists()).isFalse()
	}

	@Test
	fun pruneDoesNotFollowSymlinks() {
		val cache = tmp.newFolder("cache")
		val outside = tmp.newFolder("outside")
		val target = File(outside, "precious.txt").apply { writeText("keep") }
		val link = File(cache, "link").toPath()
		Files.createSymbolicLink(link, outside.toPath())
		File(cache, "link").setLastModified(0)

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

		assertThat(target.readText()).isEqualTo("keep")
	}

	@Test
	fun pruneDoesNotFollowSymlinkInsideStaleEntry() {
		val cache = tmp.newFolder("cache")
		val outside = tmp.newFolder("outside")
		val target = File(outside, "precious.txt").apply { writeText("keep") }
		val entry =
			File(cache, "old").apply {
				mkdirs()
				File(this, "x.jar").writeText("old")
			}
		Files.createSymbolicLink(File(entry, "link").toPath(), outside.toPath())
		entry.setLastModified(System.currentTimeMillis() - 31 * day)

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

		assertThat(entry.exists()).isFalse()
		assertThat(target.readText()).isEqualTo("keep")
	}

	@Test
	fun downloadFileCachedPrunesOldSiblingEntries() {
		val cache = tmp.newFolder("cache")
		val old =
			File(cache, "old").apply {
				mkdirs()
				File(this, "x.jar").writeText("old")
				setLastModified(System.currentTimeMillis() - 31 * day)
			}
		DownloadUtils.downloadFileCached(source(), File(tmp.newFolder("build"), "x.jar"), sha, cache, logger)
		assertThat(old.exists()).isFalse()
		assertThat(File(cache, "$sha/x.jar").exists()).isTrue()
	}

	@Test
	fun hitRefreshesEntryModificationTime() {
		val cache = tmp.newFolder("cache")
		val entry = File(cache, sha).apply { mkdirs() }
		File(entry, "x.jar").writeBytes(content)
		entry.setLastModified(System.currentTimeMillis() - 40L * 24 * 60 * 60 * 1000)
		DownloadUtils.downloadFileCached(missingUrl(), File(tmp.newFolder("build"), "x.jar"), sha, cache, logger)
		assertThat(entry.lastModified()).isGreaterThan(System.currentTimeMillis() - 60_000)
	}

	@Test
	fun shortDestinationNamesWork() {
		for (name in listOf("a", "db")) {
			val build = tmp.newFolder("build-$name")
			DownloadUtils.downloadFile(source(name), File(build, name), sha, logger)
			assertThat(File(build, name).readBytes()).isEqualTo(content)

			val cache = tmp.newFolder("cache-$name")
			val dest = File(tmp.newFolder("build2-$name"), name)
			DownloadUtils.downloadFileCached(source("c$name"), dest, sha, cache, logger)
			assertThat(dest.readBytes()).isEqualTo(content)
			assertThat(File(cache, "$sha/$name").readBytes()).isEqualTo(content)
		}
	}

	@Test
	fun emptyCacheWithValidDestinationSeedsCacheWithoutNetwork() {
		val cache = tmp.newFolder("cache")
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeBytes(content) }
		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)
		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
		assertThat(File(cache, sha).listFiles()!!.map { it.name }).containsExactly("x.jar")
	}
}
