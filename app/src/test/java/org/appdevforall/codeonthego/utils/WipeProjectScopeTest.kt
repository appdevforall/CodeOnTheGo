package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** While Instant Wipe is on, projects live only where the wipe deletes them (F1817). */
class WipeProjectScopeTest {
	@get:Rule val tmp = TemporaryFolder()

	private val root by lazy { File(tmp.root, "CodeOnTheGoProjects").apply { mkdirs() } }

	private fun dir(path: String) = File(tmp.root, path).apply { mkdirs() }

	@Test
	fun `while armed only the projects folder is allowed`() {
		assertThat(WipeProjectScope.allows(File(root, "MyApp"), wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allows(root, wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allows(dir("Download/MyApp"), wipeArmed = true, root = root)).isFalse()
		assertThat(WipeProjectScope.allows(dir("CodeOnTheGoProjects_x/MyApp"), wipeArmed = true, root = root)).isFalse()
	}

	@Test
	fun `while disarmed anywhere is allowed`() {
		assertThat(WipeProjectScope.allows(dir("Download/MyApp"), wipeArmed = false, root = root)).isTrue()
	}

	@Test
	fun `the offer lists existing folders outside the projects folder once, and never one that holds it`() {
		val inside = File(root, "Inside").apply { mkdirs() }
		val outside = dir("Download/Outside")
		val missing = File(tmp.root, "Gone")

		val listed =
			WipeProjectScope.outside(
				listOf(inside.path, outside.path, outside.path + "/.", missing.path, tmp.root.path),
				root,
			)

		assertThat(listed.map { it.canonicalPath }).containsExactly(outside.canonicalPath)
	}
}
