package com.itsaky.androidide.plugins.util

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import org.gradle.api.GradleException
import org.gradle.api.logging.Logging
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloadUtilsCacheTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val oldLockWait = DownloadUtils.lockWaitMillis
	private val children = mutableListOf<Process>()

	@Before
	fun resetPruneGuard() = DownloadUtils.resetPruneGuardForTests()

	@After
	fun restoreState() {
		DownloadUtils.lockWaitMillis = oldLockWait
		DownloadUtils.pruneRecheckHook = null
		DownloadUtils.beforeCopyHook = null
		children.forEach { it.destroyForcibly() }
	}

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
		assertThat(File(cache, "$wrong").listFiles()?.map { it.name } ?: emptyList<String>()).isEmpty()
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

	/**
	 * Skips the test only if the platform cannot make symbolic links or denies it (unsupported, access denied, or
	 * a [FileSystemException] whose reason names a privilege or permission). Anything else, such as
	 * FileAlreadyExistsException or NoSuchFileException, is rethrown. Ambiguous Windows cases: a generic
	 * FileSystemException with no such reason is rethrown, not skipped.
	 */
	private fun createSymlinkOrSkip(
		link: File,
		target: File,
	) {
		try {
			Files.createSymbolicLink(link.toPath(), target.toPath())
		} catch (e: UnsupportedOperationException) {
			Assume.assumeNoException(e)
		} catch (e: AccessDeniedException) {
			Assume.assumeNoException(e)
		} catch (e: FileSystemException) {
			// Windows without the symlink privilege reports "A required privilege is not held by the client".
			// Other reasons (file exists, missing parent, ...) are real failures and are rethrown.
			val reason = e.reason.orEmpty()
			if (reason.contains("privilege", ignoreCase = true) || reason.contains("permission", ignoreCase = true)) {
				Assume.assumeNoException(e)
			}
			throw e
		}
	}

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
		// Lock files are siblings of the entries; prune must neither delete them nor read them as entries.
		val locks =
			listOf("old", "inuse", "recent", "orphan").map { name ->
				File(cache, "$name.lock").apply {
					writeText("")
					setLastModified(now - 90 * day)
				}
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
		locks.forEach { assertThat(it.exists()).isTrue() }
	}

	@Test
	fun pruneDoesNotFollowSymlinks() {
		val cache = tmp.newFolder("cache")
		val outside = tmp.newFolder("outside")
		val target = File(outside, "precious.txt").apply { writeText("keep") }
		createSymlinkOrSkip(File(cache, "link"), outside)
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
		createSymlinkOrSkip(File(entry, "link"), outside)
		entry.setLastModified(System.currentTimeMillis() - 31 * day)

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

		assertThat(entry.exists()).isFalse()
		assertThat(target.readText()).isEqualTo("keep")
	}

	@Test
	fun pruneCacheOnceDeletesOldEntriesAndKeepsRequestedOnes() {
		val cache = tmp.newFolder("cache")
		val old =
			File(cache, "old").apply {
				mkdirs()
				File(this, "x.jar").writeText("old")
				setLastModified(System.currentTimeMillis() - 31 * day)
			}
		DownloadUtils.downloadFileCached(source(), File(tmp.newFolder("build"), "x.jar"), sha, cache, logger)
		// Stale again, so only the request itself can keep the entry.
		File(cache, sha).setLastModified(System.currentTimeMillis() - 31 * day)
		DownloadUtils.pruneCacheOnce(cache, logger)
		assertThat(old.exists()).isFalse()
		assertThat(File(cache, "$sha/x.jar").exists()).isTrue()
	}

	@Test
	fun hitRefreshesEntryModificationTime() {
		val cache = tmp.newFolder("cache")
		val entry = File(cache, sha).apply { mkdirs() }
		File(entry, "x.jar").writeBytes(content)
		// Everything the call may create exists first, so only the call's own touch can make the entry recent.
		File(cache, "$sha.lock").createNewFile()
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

	@Test(timeout = 60_000)
	fun concurrentCallsDownloadOnce() {
		val requests = AtomicInteger()
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/x.jar") { ex ->
			requests.incrementAndGet()
			Thread.sleep(400)
			ex.sendResponseHeaders(200, content.size.toLong())
			ex.responseBody.use { it.write(content) }
		}
		server.executor = Executors.newCachedThreadPool()
		server.start()
		val pool = Executors.newFixedThreadPool(2)
		try {
			val url = URL("http://127.0.0.1:${server.address.port}/x.jar")
			val cache = tmp.newFolder("cache")
			val dests = listOf(File(tmp.newFolder("b1"), "x.jar"), File(tmp.newFolder("b2"), "x.jar"))
			val barrier = CyclicBarrier(2)
			val futures =
				dests.map { dest ->
					pool.submit {
						barrier.await()
						DownloadUtils.downloadFileCached(url, dest, sha, cache, logger)
					}
				}
			futures.forEach { it.get(30, TimeUnit.SECONDS) }

			assertThat(requests.get()).isEqualTo(1)
			dests.forEach { assertThat(it.readBytes()).isEqualTo(content) }
			val entry = File(cache, sha).listFiles()!!.map { it.name }
			assertThat(entry).containsExactly("x.jar")
		} finally {
			pool.shutdownNow()
			server.stop(0)
			(server.executor as java.util.concurrent.ExecutorService).shutdownNow()
		}
	}

	@Test(timeout = 20_000)
	fun hungServerTimesOutAndRetriesOnce() {
		val connections = AtomicInteger()
		var stopping = false
		val held = mutableListOf<java.net.Socket>()
		val lock = Any()
		val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
		val acceptor =
			Thread {
				try {
					while (true) {
						val socket = server.accept()
						synchronized(lock) {
							if (stopping) {
								runCatching { socket.close() }
							} else {
								held.add(socket)
								connections.incrementAndGet()
							}
						}
					}
				} catch (_: IOException) {
				}
			}.apply {
				isDaemon = true
				start()
			}
		val oldConnect = DownloadUtils.connectTimeoutMillis
		val oldRead = DownloadUtils.readTimeoutMillis
		DownloadUtils.connectTimeoutMillis = 1_000
		DownloadUtils.readTimeoutMillis = 1_000
		try {
			val url = URL("http://127.0.0.1:${server.localPort}/x.jar")
			val build = tmp.newFolder("build")
			val dest = File(build, "x.jar")
			val cache = tmp.newFolder("cache")
			val started = System.nanoTime()
			assertThrows(IOException::class.java) {
				DownloadUtils.downloadFileCached(url, dest, sha, cache, logger)
			}
			assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10)
			assertThat(connections.get()).isEqualTo(2)
			assertThat(dest.exists()).isFalse()
			assertThat(build.listFiles()!!.toList()).isEmpty()
			assertThat(File(cache, sha).listFiles()!!.map { it.name }.filter { it.endsWith(".tmp") }).isEmpty()
		} finally {
			DownloadUtils.connectTimeoutMillis = oldConnect
			DownloadUtils.readTimeoutMillis = oldRead
			synchronized(lock) {
				stopping = true
				held.forEach { runCatching { it.close() } }
			}
			server.close()
			acceptor.join(2_000)
		}
	}

	private fun staleEntry(
		cache: File,
		name: String,
		daysOld: Long = 31,
	) = File(cache, name).apply {
		mkdirs()
		File(this, "x.jar").writeText(name)
		setLastModified(System.currentTimeMillis() - daysOld * day)
	}

	/** Starts a child JVM that locks [lockFile] and returns once it reports ready. */
	private fun startHolder(lockFile: File): Process {
		val ready = File(tmp.root, "ready-${System.nanoTime()}")
		val process = spawn(lockFile.path, ready.path)
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
		while (!ready.exists()) {
			check(process.isAlive) { "Holder exited early: ${process.inputStream.bufferedReader().readText()}" }
			check(System.nanoTime() < deadline) { "Holder was not ready in 20 s." }
			Thread.sleep(20)
		}
		return process
	}

	private fun spawn(vararg args: String): Process {
		// The worker's java.class.path may not list the test classes or the Kotlin runtime; add both.
		val cp =
			listOf(
				System.getProperty("java.class.path"),
				File(
					LockHolderMain::class.java.protectionDomain.codeSource.location
						.toURI(),
				).path,
				File(
					Unit::class.java.protectionDomain.codeSource.location
						.toURI(),
				).path,
			).joinToString(File.pathSeparator)
		val process =
			ProcessBuilder(
				System.getProperty("java.home") + "/bin/java",
				"-cp",
				cp,
				LockHolderMain::class.java.name,
				*args,
			).redirectErrorStream(true).start()
		children.add(process)
		return process
	}

	/** True if some other process holds the lock on [lockFile]. */
	private fun isHeldElsewhere(lockFile: File): Boolean {
		val process = spawn(lockFile.path)
		check(process.waitFor(20, TimeUnit.SECONDS)) { "Probe timed out." }
		return process.inputStream
			.bufferedReader()
			.readText()
			.trim() == "HELD"
	}

	private fun stop(process: Process) {
		process.destroyForcibly()
		process.waitFor(10, TimeUnit.SECONDS)
	}

	/** A server whose handler blocks on [release]; [started] counts down once a request has arrived. */
	private class SlowServer(
		private val body: ByteArray,
	) {
		val started = CountDownLatch(1)
		val release = CountDownLatch(1)
		private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val url get() = URL("http://127.0.0.1:${server.address.port}/x.jar")

		init {
			server.createContext("/x.jar") { ex ->
				started.countDown()
				release.await(30, TimeUnit.SECONDS)
				ex.sendResponseHeaders(200, body.size.toLong())
				ex.responseBody.use { it.write(body) }
			}
			server.executor = Executors.newCachedThreadPool()
			server.start()
		}

		fun stop() {
			release.countDown()
			server.stop(0)
			(server.executor as java.util.concurrent.ExecutorService).shutdownNow()
		}
	}

	@Test(timeout = 60_000)
	fun pruneSkipsEntryHeldByAnotherProcessAndTakesItAfterwards() {
		val cache = tmp.newFolder("cache")
		val entry = staleEntry(cache, "busy")
		val free = staleEntry(cache, "free")
		val holder = startHolder(File(cache, "busy.lock"))

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)
		assertThat(entry.exists()).isTrue()
		assertThat(free.exists()).isFalse()

		stop(holder)
		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)
		assertThat(entry.exists()).isFalse()
		assertThat(File(cache, "busy.lock").exists()).isTrue()
	}

	@Test(timeout = 60_000)
	fun downloadWaitsUntilAnotherProcessReleasesTheLock() {
		val cache = tmp.newFolder("cache")
		val holder = startHolder(File(cache, "$sha.lock"))
		val dest = File(tmp.newFolder("build"), "x.jar")
		val pool = Executors.newSingleThreadExecutor()
		try {
			val call = pool.submit { DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger) }
			Thread.sleep(1_500)
			assertThat(call.isDone).isFalse()
			assertThat(dest.exists()).isFalse()
			stop(holder)
			call.get(20, TimeUnit.SECONDS)
			assertThat(dest.readBytes()).isEqualTo(content)
			assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
		} finally {
			pool.shutdownNow()
		}
	}

	@Test(timeout = 60_000)
	fun validDestinationDoesNotWaitForALockHeldByAnotherProcess() {
		val cache = tmp.newFolder("cache")
		val entry = staleEntry(cache, sha)
		val holder = startHolder(File(cache, "$sha.lock"))
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeBytes(content) }
		DownloadUtils.lockWaitMillis = 5_000

		val started = System.nanoTime()
		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)
		val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

		assertThat(holder.isAlive).isTrue()
		assertThat(elapsedMillis).isLessThan(3_000)
		assertThat(dest.readBytes()).isEqualTo(content)
		// Still counts as used, so another build's prune keeps it, and the corrupt copy is replaced.
		assertThat(entry.lastModified()).isGreaterThan(System.currentTimeMillis() - 60_000)
		assertThat(File(entry, "x.jar").readBytes()).isEqualTo(content)
	}

	@Test(timeout = 60_000)
	fun downloadProceedsAfterDeadlineWhenAnotherProcessKeepsTheLock() {
		val cache = tmp.newFolder("cache")
		val holder = startHolder(File(cache, "$sha.lock"))
		DownloadUtils.lockWaitMillis = 600
		val dest = File(tmp.newFolder("build"), "x.jar")

		val started = System.nanoTime()
		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)
		val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

		assertThat(holder.isAlive).isTrue()
		assertThat(elapsedMillis).isAtLeast(500)
		assertThat(elapsedMillis).isLessThan(10_000)
		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
	}

	@Test(timeout = 60_000)
	fun downloadProceedsAfterDeadlineWhenAnotherThreadKeepsTheLock() {
		val cache = tmp.newFolder("cache")
		val slow = SlowServer(content)
		val pool = Executors.newFixedThreadPool(2)
		try {
			val holderCall =
				pool.submit {
					DownloadUtils.downloadFileCached(slow.url, File(tmp.newFolder("b1"), "x.jar"), sha, cache, logger)
				}
			assertThat(slow.started.await(20, TimeUnit.SECONDS)).isTrue()
			DownloadUtils.lockWaitMillis = 400
			val dest = File(tmp.newFolder("b2"), "x.jar")

			val started = System.nanoTime()
			DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)
			val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

			assertThat(holderCall.isDone).isFalse()
			assertThat(elapsedMillis).isAtLeast(300)
			assertThat(dest.readBytes()).isEqualTo(content)
			slow.release.countDown()
			holderCall.get(20, TimeUnit.SECONDS)
		} finally {
			slow.stop()
			pool.shutdownNow()
		}
	}

	@Test(timeout = 60_000)
	fun pruneDoesNotReleaseTheLockOfADownloaderInThisJvm() {
		val cache = tmp.newFolder("cache")
		val slow = SlowServer(content)
		val pool = Executors.newSingleThreadExecutor()
		try {
			val holderCall =
				pool.submit {
					DownloadUtils.downloadFileCached(slow.url, File(tmp.newFolder("b1"), "x.jar"), sha, cache, logger)
				}
			assertThat(slow.started.await(20, TimeUnit.SECONDS)).isTrue()
			val entry = File(cache, sha)
			entry.setLastModified(System.currentTimeMillis() - 40 * day)
			val lockFile = File(cache, "$sha.lock")
			assertThat(isHeldElsewhere(lockFile)).isTrue()

			DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

			assertThat(entry.exists()).isTrue()
			// Closing a second channel on the lock file would have dropped this process's file lock.
			assertThat(isHeldElsewhere(lockFile)).isTrue()
			slow.release.countDown()
			holderCall.get(20, TimeUnit.SECONDS)
		} finally {
			slow.stop()
			pool.shutdownNow()
		}
	}

	@Test
	fun pruneRechecksEntryAgeOnceLocked() {
		val cache = tmp.newFolder("cache")
		val entry = staleEntry(cache, "touched")
		val other = staleEntry(cache, "untouched")
		DownloadUtils.pruneRecheckHook = { if (it.name == "touched") it.setLastModified(System.currentTimeMillis()) }

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

		assertThat(entry.exists()).isTrue()
		assertThat(File(entry, "x.jar").exists()).isTrue()
		assertThat(other.exists()).isFalse()
	}

	@Test(timeout = 60_000)
	fun pruneLeavesStaleTmpInLockedEntryAlone() {
		val cache = tmp.newFolder("cache")
		val entry = staleEntry(cache, "busy", daysOld = 1)
		val oldTmp =
			File(entry, "x.jar.tmp").apply {
				writeText("t")
				setLastModified(System.currentTimeMillis() - 3 * 60 * 60 * 1000)
			}
		val holder = startHolder(File(cache, "busy.lock"))

		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)
		assertThat(oldTmp.exists()).isTrue()

		stop(holder)
		DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)
		assertThat(oldTmp.exists()).isFalse()
		assertThat(File(entry, "x.jar").exists()).isTrue()
	}

	@Test
	fun pruneDoesNothingWhenTheCacheRootIsASymlink() {
		val real = tmp.newFolder("real")
		val entry = staleEntry(real, "old")
		val link = File(tmp.root, "cache-link")
		createSymlinkOrSkip(link, real)

		DownloadUtils.pruneCache(link, keep = emptySet(), logger = logger)

		assertThat(entry.exists()).isTrue()
	}

	@Test
	fun unusableCacheWithValidDestinationUsesItWithoutNetwork() {
		// A regular file where the cache root should be: the entry directory cannot be created.
		val cache = tmp.newFile("cache-is-a-file")
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeBytes(content) }

		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(dest.parentFile.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	@Test
	fun unusableCacheWithoutValidDestinationDownloadsToDestination() {
		val cache = tmp.newFile("cache-is-a-file")
		val build = tmp.newFolder("build")
		val dest = File(build, "x.jar").apply { writeText("stale") }

		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(build.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	@Test
	fun unopenableLockFileFallsBackToDestination() {
		val cache = tmp.newFolder("cache")
		// A directory where the lock file should be: opening it fails with an IOException.
		File(cache, "$sha.lock").mkdirs()
		val build = tmp.newFolder("build")
		val dest = File(build, "x.jar")

		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(File(cache, "$sha/x.jar").exists()).isFalse()
		assertThat(build.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	@Test
	fun vanishedEntryWithUnusableCacheFallsBackToDestination() {
		val cache = tmp.newFolder("cache")
		val build = tmp.newFolder("build")
		val dest = File(build, "x.jar")
		// After the first locked section: the entry is pruned and the cache becomes unusable (a directory
		// where the lock file should be), so the re-download under the lock cannot happen.
		DownloadUtils.beforeCopyHook = {
			File(cache, "$sha/x.jar").delete()
			File(cache, "$sha.lock").apply {
				delete()
				mkdirs()
			}
		}

		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

		// Otherwise the cache was still usable and the fallback was not exercised.
		assertThat(File(cache, "$sha/x.jar").exists()).isFalse()
		assertThat(File(cache, "$sha.lock").isDirectory).isTrue()
		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(build.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	/** A cache entry with the right bytes that this user cannot read. */
	private fun unreadableEntry(cache: File): File {
		val cached = File(cache, "$sha/x.jar")
		cached.parentFile.mkdirs()
		cached.writeBytes(content)
		cached.setReadable(false, false)
		Assume.assumeFalse("file is still readable (running as root?)", cached.canRead())
		return cached
	}

	@Test
	fun unreadableCachedFileIsReplacedFromAValidDestination() {
		val cache = tmp.newFolder("cache")
		val cached = unreadableEntry(cache)
		val dest = File(tmp.newFolder("build"), "x.jar").apply { writeBytes(content) }

		DownloadUtils.downloadFileCached(missingUrl(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(cached.readBytes()).isEqualTo(content)
	}

	@Test
	fun unreadableCachedFileIsDownloadedAgain() {
		val cache = tmp.newFolder("cache")
		val cached = unreadableEntry(cache)
		val dest = File(tmp.newFolder("build"), "x.jar")

		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(cached.readBytes()).isEqualTo(content)
	}

	@Test
	fun readOnlyEntryDirFallsBackToDestinationWithoutRetryingTheLocalWrite() {
		val requests = AtomicInteger()
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		server.createContext("/x.jar") { ex ->
			requests.incrementAndGet()
			ex.sendResponseHeaders(200, content.size.toLong())
			ex.responseBody.use { it.write(content) }
		}
		server.start()
		val cache = tmp.newFolder("cache")
		val entry = File(cache, sha).apply { mkdirs() }
		val build = tmp.newFolder("build")
		val dest = File(build, "x.jar")
		try {
			entry.setWritable(false)
			Assume.assumeFalse("directory is still writable (running as root?)", entry.canWrite())

			DownloadUtils.downloadFileCached(URL("http://127.0.0.1:${server.address.port}/x.jar"), dest, sha, cache, logger)

			assertThat(dest.readBytes()).isEqualTo(content)
			assertThat(build.listFiles()!!.map { it.name }).containsExactly("x.jar")
			// The local write fails before any connection and is not retried; the fallback downloadFile makes the
			// only request.
			assertThat(requests.get()).isEqualTo(1)
		} finally {
			entry.setWritable(true)
			server.stop(0)
		}
	}

	@Test
	fun symlinkedLockFileFallsBackAndLeavesTheLinkTargetAlone() {
		val cache = tmp.newFolder("cache")
		val outside = File(tmp.newFolder("outside"), "target")
		createSymlinkOrSkip(File(cache, "$sha.lock"), outside)
		val build = tmp.newFolder("build")
		val dest = File(build, "x.jar")

		DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

		assertThat(dest.readBytes()).isEqualTo(content)
		assertThat(outside.exists()).isFalse()
		assertThat(File(cache, "$sha/x.jar").exists()).isFalse()
		assertThat(build.listFiles()!!.map { it.name }).containsExactly("x.jar")
	}

	/**
	 * Holds [lockFile] with a channel of this JVM while [block] runs, like another classloader's copy of
	 * DownloadUtils would. Closing this channel, or any other channel on the file, releases the lock.
	 */
	private fun <T> withLockHeldInThisJvm(
		lockFile: File,
		block: () -> T,
	): T =
		FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
			val lock = channel.lock()
			val result = block()
			assertThat(lock.isValid).isTrue()
			result
		}

	@Test(timeout = 60_000)
	fun downloadProceedsWithoutTheLockWhenThisJvmAlreadyHoldsIt() {
		val cache = tmp.newFolder("cache")
		val lockFile = File(cache, "$sha.lock")
		val dest = File(tmp.newFolder("build"), "x.jar")

		withLockHeldInThisJvm(lockFile) {
			DownloadUtils.downloadFileCached(source(), dest, sha, cache, logger)

			assertThat(dest.readBytes()).isEqualTo(content)
			assertThat(File(cache, "$sha/x.jar").readBytes()).isEqualTo(content)
			// A channel we closed would have dropped the lock of the other holder.
			assertThat(isHeldElsewhere(lockFile)).isTrue()
		}
	}

	@Test(timeout = 60_000)
	fun pruneSkipsEntryWhenThisJvmAlreadyHoldsItsLock() {
		val cache = tmp.newFolder("cache")
		val entry = staleEntry(cache, "busy")
		val lockFile = File(cache, "busy.lock")

		withLockHeldInThisJvm(lockFile) {
			DownloadUtils.pruneCache(cache, keep = emptySet(), logger = logger)

			assertThat(entry.exists()).isTrue()
			assertThat(File(entry, "x.jar").exists()).isTrue()
			assertThat(isHeldElsewhere(lockFile)).isTrue()
		}
	}

	/** An http URL whose connection fails in getInputStream and counts disconnect() calls. */
	private fun failingUrl(disconnects: AtomicInteger): URL {
		val handler =
			object : URLStreamHandler() {
				override fun openConnection(u: URL): URLConnection =
					object : HttpURLConnection(u) {
						override fun connect() {}

						override fun disconnect() {
							disconnects.incrementAndGet()
						}

						override fun usingProxy() = false

						override fun getInputStream(): java.io.InputStream = throw IOException("boom")
					}
			}
		return URL(null, "http://example.invalid/x.jar", handler)
	}

	@Test
	fun connectionIsDisconnectedWhenGetInputStreamThrows() {
		val disconnects = AtomicInteger()
		val dest = File(tmp.newFolder("build"), "x.jar")

		assertThrows(IOException::class.java) {
			DownloadUtils.downloadFile(failingUrl(disconnects), dest, sha, logger)
		}

		// One attempt plus the single retry.
		assertThat(disconnects.get()).isEqualTo(2)
		assertThat(dest.parentFile.listFiles()!!.toList()).isEmpty()
	}
}
