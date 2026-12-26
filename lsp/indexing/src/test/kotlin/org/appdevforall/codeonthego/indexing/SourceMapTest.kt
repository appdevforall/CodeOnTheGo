package org.appdevforall.codeonthego.indexing

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class SourceMapTest {
	private val map = SourceMap().apply { addAll(mapOf("/b/lib.jar" to 1L, "/a/lib.jar" to 1L, "/c/x.jar" to 2L)) }

	@Test
	fun `a scope reports each source under every requested path that reaches it`() {
		assertThat(map.resolve(listOf("/b/lib.jar", "/c/x.jar")))
			.containsExactly(1L, listOf("/b/lib.jar"), 2L, listOf("/c/x.jar"))
		assertThat(map.resolve(listOf("/b/lib.jar", "/a/lib.jar")))
			.containsExactly(1L, listOf("/a/lib.jar", "/b/lib.jar"))
	}

	@Test
	fun `two requested paths that share a source are both reported, sorted, without duplicates`() {
		assertThat(map.resolve(listOf("/b/lib.jar", "/a/lib.jar", "/b/lib.jar")))
			.containsExactly(1L, listOf("/a/lib.jar", "/b/lib.jar"))
	}

	@Test
	fun `a path that reaches no source is dropped`() {
		assertThat(map.resolve(listOf("/none.jar"))).isEmpty()
		assertThat(map.resolve(emptyList())).isEmpty()
	}

	@Test
	fun `an unscoped resolve reaches every source under its first path`() {
		assertThat(map.firstPathOf(1L)).isEqualTo("/a/lib.jar")
		assertThat(map.firstPathOf(2L)).isEqualTo("/c/x.jar")
		assertThat(map.firstPathOf(3L)).isNull()
	}

	@Test
	fun `removing one of two paths to a source reports it under the other`() {
		map.removeAll(listOf("/a/lib.jar"))

		assertThat(map.firstPathOf(1L)).isEqualTo("/b/lib.jar")
		assertThat(map.sidOf("/a/lib.jar")).isNull()
	}

	@Test
	fun `removing every path to a source forgets it`() {
		map.removeAll(listOf("/a/lib.jar", "/b/lib.jar"))

		assertThat(map.firstPathOf(1L)).isNull()
		assertThat(map.resolve(listOf("/b/lib.jar"))).isEmpty()
	}

	@Test
	fun `a path moved to another source leaves the first`() {
		map.addAll(mapOf("/a/lib.jar" to 2L))

		assertThat(map.firstPathOf(1L)).isEqualTo("/b/lib.jar")
		assertThat(map.firstPathOf(2L)).isEqualTo("/a/lib.jar")
	}

	@Test
	fun `clear forgets everything`() {
		map.clear()

		assertThat(map.sidOf("/c/x.jar")).isNull()
		assertThat(map.firstPathOf(2L)).isNull()
	}

	@Test
	fun `allPaths lists every source with all its paths, sorted`() {
		assertThat(map.allPaths()).containsExactly(1L, listOf("/a/lib.jar", "/b/lib.jar"), 2L, listOf("/c/x.jar"))
		map.removeAll(listOf("/c/x.jar"))
		assertThat(map.allPaths()).containsExactly(1L, listOf("/a/lib.jar", "/b/lib.jar"))
	}
}
