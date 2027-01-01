package org.appdevforall.codeonthego.lsp.kotlin

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.stream.Stream

class KotlinSourcesTest {
	@get:Rule
	val tempDir = TemporaryFolder()

	@Test
	fun `a root with a kt file has Kotlin sources`() {
		val root = tempDir.newFolder("src")
		root.resolve("a/b").mkdirs()
		root.resolve("a/b/Main.kt").writeText("")

		assertThat(containsKotlinSource(root.toPath())).isTrue()
	}

	@Test
	fun `a root with a kts file has Kotlin sources`() {
		val root = tempDir.newFolder("src")
		root.resolve("script.kts").writeText("")

		assertThat(containsKotlinSource(root.toPath())).isTrue()
	}

	@Test
	fun `a root with only Java files has no Kotlin sources`() {
		val root = tempDir.newFolder("src")
		root.resolve("Main.java").writeText("")

		assertThat(containsKotlinSource(root.toPath())).isFalse()
	}

	@Test
	fun `a missing root has no Kotlin sources`() {
		assertThat(containsKotlinSource(tempDir.root.toPath().resolve("missing"))).isFalse()
	}

	@Test
	fun `an entry that vanishes mid-walk counts as Kotlin`() {
		val root = tempDir.newFolder("src").toPath()
		val failing: (Path) -> Stream<Path> = {
			Stream.of(it).map<Path> { path -> throw UncheckedIOException(NoSuchFileException(path.toString())) }
		}

		assertThat(containsKotlinSource(root, failing)).isTrue()
	}

	@Test
	fun `a root that cannot be opened counts as Kotlin`() {
		val root = tempDir.newFolder("src").toPath()

		assertThat(containsKotlinSource(root) { throw AccessDeniedException(it.toString()) }).isTrue()
	}
}
