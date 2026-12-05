package org.appdevforall.codeonthego.indexing

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class SourceMapTest {
	private val map = SourceMap(mapOf("/b/lib.jar" to 1L, "/a/lib.jar" to 1L, "/c/x.jar" to 2L))

	@Test
	fun `a scope reports each source under its requested path that sorts first`() {
		assertThat(map.resolve(listOf("/b/lib.jar", "/c/x.jar"))).containsExactly(1L, "/b/lib.jar", 2L, "/c/x.jar")
		assertThat(map.resolve(listOf("/b/lib.jar", "/a/lib.jar"))).containsExactly(1L, "/a/lib.jar")
	}

	@Test
	fun `a path that reaches no source is dropped`() {
		assertThat(map.resolve(listOf("/none.jar"))).isEmpty()
		assertThat(map.resolve(emptyList())).isEmpty()
	}

	@Test
	fun `an unscoped resolve reaches every source under its first path`() {
		assertThat(map.resolve(null)).containsExactly(1L, "/a/lib.jar", 2L, "/c/x.jar")
		assertThat(map.firstPathOf(1L)).isEqualTo("/a/lib.jar")
		assertThat(map.firstPathOf(3L)).isNull()
	}
}
