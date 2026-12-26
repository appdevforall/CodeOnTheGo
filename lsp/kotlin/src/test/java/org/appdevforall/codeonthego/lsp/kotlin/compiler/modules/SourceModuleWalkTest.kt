package org.appdevforall.codeonthego.lsp.kotlin.compiler.modules

import com.google.common.truth.Truth.assertThat
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.sentry.Sentry
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.name

class SourceModuleWalkTest : KtLspTest() {
	private val sourceRoot: Path
		get() = env.sourceRoots.first()

	@Test
	fun `a folder that cannot be read is skipped and reported, and the rest is listed`() {
		// The setup needs Linux's path limit of 4096 bytes; macOS rejects each half at 1024.
		assumeTrue(System.getProperty("os.name") == "Linux")
		createSourceFile("Kept.kt", "class Kept")
		val module = env.modules.first { it.isSourceModule }

		mockkStatic(Sentry::class)
		try {
			val names = withUnreadableFolder { module.computeFiles(extended = true).map { it.name }.toList() }

			assertThat(names).containsExactly("Kept.kt")
			verify(exactly = 1) { Sentry.captureException(any<IOException>()) }
		} finally {
			unmockkStatic(Sentry::class)
		}
	}

	@Test
	fun `a folder deleted during the walk is skipped and not reported`() {
		val folders = listOf("one", "two").map { sourceRoot.resolve(it).createDirectories() }
		folders.forEach { it.resolve("${it.name}.kt").createFile() }

		mockkStatic(Sentry::class)
		try {
			// The first file visited deletes the folder the walk has not reached yet.
			var deleted = false
			val files =
				sourceFilesUnder(sourceRoot) { visited ->
					if (!deleted) {
						deleted = true
						val other = folders.first { it != visited.parent }
						assertThat(other.toFile().deleteRecursively()).isTrue()
					}
				}

			assertThat(files).hasSize(1)
			verify(exactly = 0) { Sentry.captureException(any()) }
		} finally {
			unmockkStatic(Sentry::class)
		}
	}

	/**
	 * Runs [action] while the source root holds a folder whose path is too long to list. Permissions
	 * would not do: tests can run as root. Each half is short enough to create; moving one under the
	 * other is not checked against the limit.
	 */
	private fun <R> withUnreadableFolder(action: () -> R): R {
		val segment = "d".repeat(200)
		val half = List(12) { segment }.joinToString("/")
		val top = sourceRoot.resolve(half).createDirectories()
		val bottom = sourceRoot.resolveSibling("bottom")
		bottom.resolve(half).createDirectories()
		val moved = Files.move(bottom, top.resolve("bottom"))
		return try {
			action()
		} finally {
			// Back within the limit, so the temporary folder can be deleted.
			Files.move(moved, bottom)
		}
	}
}
