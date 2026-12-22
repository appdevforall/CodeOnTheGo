package org.appdevforall.codeonthego.tooling.impl.progress

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TransformCacheCounterTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val caches by lazy { File(tmp.root, "caches") }

	private fun transforms(version: String) = File(caches, "$version/transforms").apply { mkdirs() }

	private fun File.addEntries(
		count: Int,
		prefix: String = "e",
	) = repeat(count) { File(this, "$prefix$it").mkdir() }

	@Test
	fun `counts only the entries added after it was created`() {
		val t = transforms("9.6.1")
		File(t, ".internal").mkdir()
		t.addEntries(3, prefix = "old")
		val counter = TransformCacheCounter(caches)

		t.addEntries(7)

		assertThat(counter.added()).isEqualTo(7)
	}

	@Test
	fun `adds up every Gradle version's cache`() {
		val bundled = transforms("9.6.1")
		val other = transforms("8.14")
		val counter = TransformCacheCounter(caches)

		bundled.addEntries(2)
		other.addEntries(3)

		assertThat(counter.added()).isEqualTo(5)
	}

	@Test
	fun `the shared transforms-N cache of older Gradle counts too`() {
		val shared = File(caches, "transforms-4").apply { mkdirs() }
		File(shared, "transforms-4.lock").writeText("")
		val versioned = transforms("9.6.1")
		val counter = TransformCacheCounter(caches)

		shared.addEntries(4)
		versioned.addEntries(1)

		assertThat(counter.added()).isEqualTo(5)
	}

	@Test
	fun `a version cache created during the run counts`() {
		transforms("9.6.1")
		val counter = TransformCacheCounter(caches)

		transforms("9.7").addEntries(4)

		assertThat(counter.added()).isEqualTo(4)
	}

	@Test
	fun `never goes below zero when the cache cleanup removes entries`() {
		val t = transforms("9.6.1")
		t.addEntries(5, prefix = "old")
		val counter = TransformCacheCounter(caches)

		File(t, "old0").delete()
		File(t, "old1").delete()

		assertThat(counter.added()).isEqualTo(0)
	}

	@Test
	fun `a missing caches folder counts nothing`() {
		val counter = TransformCacheCounter(File(tmp.root, "absent"))

		assertThat(counter.added()).isEqualTo(0)
	}

	@Test
	fun `the link count matches a listing of the entries`() {
		val t = transforms("9.6.1")
		File(t, ".internal").mkdir()
		t.addEntries(12)

		// The test machine's file system decides which path runs; both must agree with the listing.
		assertThat(transformCacheEntryCount(t)).isEqualTo(t.list()!!.size.toLong())
	}

	@Test
	fun `a file system with no directory link count gets a listing`() {
		val t = transforms("9.6.1")
		t.addEntries(4)

		// btrfs and FUSE report 1 for every directory.
		assertThat(transformCacheEntryCount(t, linkCount = { 1L })).isEqualTo(4)
	}

	@Test
	fun `a directory link count of 2 plus its subdirectories is used without a listing`() {
		val t = transforms("9.6.1")

		assertThat(transformCacheEntryCount(t, linkCount = { 2L + 1_965 })).isEqualTo(1_965)
	}
}
