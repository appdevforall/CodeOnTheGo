package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** While Instant Wipe is on, projects live only where the wipe deletes them (F1817). */
class WipeProjectScopeTest {
	@get:Rule val tmp = TemporaryFolder()

	private val root by lazy { File(tmp.root, "CodeOnTheGoProjects").apply { mkdirs() } }

	// The app's data folder, which a wipe empties.
	private val data by lazy { File(tmp.root, "data").apply { mkdirs() } }
	private val savedOwnFolders = WipeProjectScope.ownFolders

	@Before
	fun setUp() {
		WipeProjectScope.ownFolders = { listOf(data) }
	}

	@After
	fun tearDown() {
		WipeProjectScope.ownFolders = savedOwnFolders
	}

	private fun dir(path: String) = File(tmp.root, path).apply { mkdirs() }

	@Test
	fun `while armed only the projects folder is allowed`() {
		assertThat(WipeProjectScope.allows(File(root, "MyApp"), wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allows(root, wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allows(dir("Download/MyApp"), wipeArmed = true, root = root)).isFalse()
		assertThat(WipeProjectScope.allows(dir("CodeOnTheGoProjects_x/MyApp"), wipeArmed = true, root = root)).isFalse()
	}

	@Test
	fun `a project name cannot lead a new project out of the projects folder`() {
		dir("Work")
		assertThat(WipeProjectScope.allowsNew(root, "MyApp", wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allowsNew(root, "../Work/App", wipeArmed = true, root = root)).isFalse()
		assertThat(WipeProjectScope.allowsNew(dir("Download"), "../CodeOnTheGoProjects/App", wipeArmed = true, root = root)).isTrue()
	}

	@Test
	fun `a project in the terminal's home, which the wipe empties, is allowed and not offered for deletion`() {
		val home = dir("data/files/home/MyApp")
		val link = Files.createSymbolicLink(File(tmp.root, "link").toPath(), home.toPath()).toFile()

		assertThat(WipeProjectScope.allows(home, wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.allows(link, wipeArmed = true, root = root)).isTrue()
		assertThat(WipeProjectScope.outside(listOf(home.path, link.path), root)).isEmpty()
	}

	@Test
	fun `a link in the terminal's home to a folder elsewhere is outside, since the wipe does not follow it`() {
		// Termux's ~/storage/shared is such a link.
		dir("Download/MyApp")
		val storage = dir("data/files/home/storage")
		val shared = Files.createSymbolicLink(File(storage, "shared").toPath(), File(tmp.root, "Download").toPath()).toFile()
		val project = File(shared, "MyApp")

		assertThat(WipeProjectScope.allows(project, wipeArmed = true, root = root)).isFalse()
		assertThat(WipeProjectScope.outside(listOf(project.path), root)).containsExactly(project)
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
