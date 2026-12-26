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

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.zipfs2.listing.JarListing
import com.itsaky.androidide.zipfs2.listing.JarListingCache
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** [JarListingCache] must share one listing per JAR and rebuild it when the JAR changes. */
class JarListingCacheTest {
	private lateinit var tmpDir: File
	private val builds = AtomicInteger()
	private val cache =
		JarListingCache { jar ->
			builds.incrementAndGet()
			JarListing.read(jar)
		}

	@Before
	fun setUp() {
		tmpDir =
			File.createTempFile("jar-listing-cache-test", "").apply {
				delete()
				mkdirs()
			}
	}

	@After
	fun tearDown() {
		tmpDir.deleteRecursively()
	}

	private fun jar(
		vararg names: String,
		name: String = "fixture.jar",
	): Path {
		val file = File(tmpDir, name)
		ZipOutputStream(file.outputStream()).use { zip ->
			for (entry in names) {
				zip.putNextEntry(ZipEntry(entry))
				zip.write(entry.toByteArray())
				zip.closeEntry()
			}
		}
		return file.toPath()
	}

	@Test
	fun `unchanged jar returns the same listing`() {
		val jar = jar("a/B.class")

		val first = cache.get(jar)
		val second = cache.get(jar)

		assertThat(second).isSameInstanceAs(first)
		assertThat(builds.get()).isEqualTo(1)
	}

	@Test
	fun `rewritten jar with new size or mtime returns a new listing and notifies once`() {
		val jar = jar("a/B.class")
		val dropped = ConcurrentLinkedQueue<Path>()
		cache.addListener { dropped.add(it) }
		val first = cache.get(jar)

		jar("a/B.class", "a/C.class")
		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))
		val second = cache.get(jar)

		assertThat(second).isNotSameInstanceAs(first)
		assertThat(second.find("/a/C.class")).isAtLeast(0)
		assertThat(dropped.toList()).containsExactly(jar.toAbsolutePath().normalize())
	}

	@Test
	fun `a rebuilt snapshot has a greater generation and the jar's size and mtime`() {
		val jar = jar("a/B.class")
		val first = cache.snapshot(jar)

		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))
		val second = cache.snapshot(jar)

		assertThat(cache.snapshot(jar)).isSameInstanceAs(second)
		assertThat(second.listing()).isSameInstanceAs(cache.get(jar))
		assertThat(second.generation()).isGreaterThan(first.generation())
		assertThat(second.size()).isEqualTo(Files.size(jar))
		assertThat(second.modifiedNanos() / 1_000_000).isEqualTo(Files.getLastModifiedTime(jar).toMillis())
	}

	@Test
	fun `peek returns the cached snapshot without rebuilding a changed jar`() {
		val jar = jar("a/B.class")
		assertThat(cache.peek(jar)).isNull()
		val first = cache.snapshot(jar)

		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))

		assertThat(cache.peek(jar)).isSameInstanceAs(first)
		assertThat(builds.get()).isEqualTo(1)
	}

	@Test
	fun `same size jar with a different mtime is rebuilt`() {
		val jar = jar("a/B.class")
		val first = cache.get(jar)

		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))

		assertThat(cache.get(jar)).isNotSameInstanceAs(first)
	}

	@Test
	fun `sixteen threads on a cold jar build it once`() {
		val jar = jar("a/B.class")
		val pool = Executors.newFixedThreadPool(16)
		val start = CountDownLatch(1)
		val results =
			(1..16).map {
				pool.submit<JarListing> {
					start.await()
					cache.get(jar)
				}
			}

		start.countDown()
		val listings = results.map { it.get(30, TimeUnit.SECONDS) }
		pool.shutdown()

		assertThat(builds.get()).isEqualTo(1)
		assertThat(listings.toSet()).hasSize(1)
	}

	@Test
	fun `invalidate drops the listing and notifies`() {
		val jar = jar("a/B.class")
		val dropped = ConcurrentLinkedQueue<Path>()
		cache.addListener { dropped.add(it) }
		val first = cache.get(jar)

		cache.invalidate(jar)
		val second = cache.get(jar)

		assertThat(dropped).hasSize(1)
		assertThat(second).isNotSameInstanceAs(first)
		assertThat(builds.get()).isEqualTo(2)
	}

	@Test
	fun `invalidate of an uncached jar does not notify`() {
		val dropped = ConcurrentLinkedQueue<Path>()
		cache.addListener { dropped.add(it) }

		cache.invalidate(jar("a/B.class"))

		assertThat(dropped).isEmpty()
	}

	@Test
	fun `a deleted jar drops its listing and notifies`() {
		val jar = jar("a/B.class")
		val dropped = ConcurrentLinkedQueue<Path>()
		cache.addListener { dropped.add(it) }
		cache.get(jar)

		Files.delete(jar)

		assertThrows(NoSuchFileException::class.java) { cache.get(jar) }
		assertThat(dropped.toList()).containsExactly(jar.toAbsolutePath().normalize())
	}

	@Test
	fun `clear drops every listing and notifies once per jar`() {
		val one = jar("a/B.class", name = "one.jar")
		val two = jar("a/C.class", name = "two.jar")
		val dropped = ConcurrentLinkedQueue<Path>()
		cache.addListener { dropped.add(it) }
		cache.get(one)
		cache.get(two)

		cache.clear()

		assertThat(cache.peek(one)).isNull()
		assertThat(cache.peek(two)).isNull()
		assertThat(dropped.toList()).containsExactly(one.toAbsolutePath().normalize(), two.toAbsolutePath().normalize())
	}

	@Test
	fun `clear reports a release, and a changed, invalidated or deleted jar an invalidation`() {
		val jar = jar("a/B.class")
		val invalidated = AtomicInteger()
		val released = AtomicInteger()
		cache.addListener({ invalidated.incrementAndGet() }, { released.incrementAndGet() })

		cache.get(jar)
		cache.clear()
		assertThat(listOf(invalidated.get(), released.get())).containsExactly(0, 1).inOrder()

		cache.get(jar)
		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))
		cache.get(jar)
		assertThat(listOf(invalidated.get(), released.get())).containsExactly(1, 1).inOrder()

		cache.invalidate(jar)
		assertThat(listOf(invalidated.get(), released.get())).containsExactly(2, 1).inOrder()

		cache.get(jar)
		Files.delete(jar)
		assertThrows(NoSuchFileException::class.java) { cache.get(jar) }
		assertThat(listOf(invalidated.get(), released.get())).containsExactly(3, 1).inOrder()
	}

	@Test
	fun `a cleared listing still held is returned again without a rebuild`() {
		val jar = jar("a/B.class")
		val held = cache.snapshot(jar)

		cache.clear()
		assertThat(cache.peek(jar)).isNull()

		assertThat(cache.snapshot(jar)).isSameInstanceAs(held)
		assertThat(cache.peek(jar)).isSameInstanceAs(held)
		assertThat(builds.get()).isEqualTo(1)
	}

	@Test
	fun `a lookup that waited while the jar was rewritten returns the new jar's snapshot`() {
		val jar = jar("a/B.class")
		val waiting = AtomicReference<JarListingCache.Snapshot>()
		lateinit var waiter: Thread
		lateinit var cache: JarListingCache
		val isFirst = AtomicBoolean(true)
		cache =
			JarListingCache { path ->
				if (isFirst.getAndSet(false)) {
					waiter = thread { waiting.set(cache.snapshot(jar)) }
					awaitWaiting(waiter)
					Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))
				}
				JarListing.read(path)
			}

		cache.snapshot(jar)
		waiter.join(10_000)

		assertThat(waiting.get().describes(jar)).isTrue()
	}

	@Test
	fun `a lookup that missed the jar while it was replaced keeps the new listing`() {
		val jar = jar("a/B.class")
		val moved = jar.resolveSibling("moved.jar")
		val waiting = AtomicReference<Result<JarListingCache.Snapshot>>()
		val dropped = AtomicInteger()
		lateinit var waiter: Thread
		lateinit var cache: JarListingCache
		cache =
			JarListingCache { path ->
				Files.move(jar, moved)
				waiter = thread { waiting.set(runCatching { cache.snapshot(jar) }) }
				awaitWaiting(waiter)
				Files.move(moved, jar)
				JarListing.read(path)
			}
		cache.addListener { dropped.incrementAndGet() }

		val listed = cache.snapshot(jar)
		waiter.join(10_000)

		assertThat(waiting.get().getOrThrow()).isSameInstanceAs(listed)
		assertThat(cache.peek(jar)).isSameInstanceAs(listed)
		assertThat(dropped.get()).isEqualTo(0)
	}

	private fun awaitWaiting(thread: Thread) {
		val deadline = System.nanoTime() + 10_000_000_000L
		while (thread.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
		assertThat(thread.state).isEqualTo(Thread.State.WAITING)
	}

	@Test
	fun `a cleared listing nothing holds is freed`() {
		val jar = jar("a/B.class")
		val listing = WeakReference(cache.get(jar))

		cache.clear()
		val deadline = System.nanoTime() + 10_000_000_000L
		while (listing.get() != null && System.nanoTime() < deadline) {
			System.gc()
			Thread.sleep(20)
		}

		assertThat(listing.get()).isNull()
	}

	@Test
	fun `a jar changed, invalidated or deleted after a clear is reported while its listing is held`() {
		val jar = jar("a/B.class")
		val invalidated = AtomicInteger()
		val dropped = AtomicInteger()
		cache.addListener({ invalidated.incrementAndGet() }, {})
		cache.addListener { dropped.incrementAndGet() }

		val first = cache.snapshot(jar)
		cache.clear()
		Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 5_000))
		val second = cache.snapshot(jar)
		assertThat(second.generation()).isGreaterThan(first.generation())
		assertThat(listOf(invalidated.get(), dropped.get())).containsExactly(1, 1).inOrder()

		cache.clear()
		cache.invalidate(jar)
		assertThat(listOf(invalidated.get(), dropped.get())).containsExactly(2, 2).inOrder()

		val third = cache.snapshot(jar)
		cache.clear()
		Files.delete(jar)
		assertThrows(NoSuchFileException::class.java) { cache.snapshot(jar) }
		assertThat(third.generation()).isGreaterThan(second.generation())
		assertThat(listOf(invalidated.get(), dropped.get())).containsExactly(3, 3).inOrder()
	}

	@Test
	fun `a throwing listener does not stop clear from dropping the other jars`() {
		val one = jar("a/B.class", name = "one.jar")
		val two = jar("a/C.class", name = "two.jar")
		cache.addListener { throw IllegalStateException("listener") }
		cache.get(one)
		cache.get(two)

		val failure = runCatching { cache.clear() }.exceptionOrNull()

		assertThat(failure?.message).isEqualTo("listener")
		assertThat(cache.peek(one)).isNull()
		assertThat(cache.peek(two)).isNull()
	}

	@Test
	fun `the compiled class never names ConcurrentHashMap's KeySetView`() {
		// Android 9 has no ConcurrentHashMap.keySet() returning KeySetView (ADFA-7482); see the field comment.
		val bytes =
			JarListingCache::class.java
				.getResourceAsStream("JarListingCache.class")!!
				.use { it.readBytes() }
		val classFile = String(bytes, Charsets.ISO_8859_1)

		assertThat(classFile).doesNotContain("ConcurrentHashMap\$KeySetView")
	}

	@Test
	fun `a failed build caches nothing and is retried`() {
		val file = File(tmpDir, "bad.jar").apply { writeText("not a zip") }

		repeat(2) { runCatching { cache.get(file.toPath()) } }

		assertThat(builds.get()).isEqualTo(2)
		assertThat(runCatching { cache.get(file.toPath()) }.isFailure).isTrue()
	}

	@Test
	fun `a listener may invalidate and get the same jar without deadlock`() {
		val jar = jar("a/B.class")
		cache.addListener {
			cache.invalidate(it)
			cache.get(it)
		}
		cache.get(jar)
		val pool = Executors.newSingleThreadExecutor()

		val result =
			pool.submit<JarListing> {
				cache.invalidate(jar)
				cache.get(jar)
			}

		assertThat(result.get(10, TimeUnit.SECONDS)).isNotNull()
		pool.shutdown()
	}

	@Test
	fun `a throwing listener does not stop later listeners and the failure surfaces`() {
		val jar = jar("a/B.class")
		val called = AtomicInteger()
		cache.addListener { throw IllegalStateException("first") }
		cache.addListener { called.incrementAndGet() }
		cache.get(jar)

		val failure = runCatching { cache.invalidate(jar) }.exceptionOrNull()

		assertThat(failure).hasMessageThat().isEqualTo("first")
		assertThat(called.get()).isEqualTo(1)
	}
}
