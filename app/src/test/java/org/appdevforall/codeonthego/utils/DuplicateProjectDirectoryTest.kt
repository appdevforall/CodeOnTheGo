package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.utils.SharedEnvironment.LEGACY_PROJECT_CACHE_DIR_NAME
import org.appdevforall.codeonthego.utils.SharedEnvironment.PROJECT_CACHE_DIR_NAME
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

class DuplicateProjectDirectoryTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	@Test
	fun `the copy holds every file and folder of the project and the original is unchanged`() {
		val source = project("App")
		val target = File(source.parentFile, "App copy")

		duplicateProjectDirectory(source, target)

		assertThat(relativeTree(target)).containsExactlyElementsIn(relativeTree(source))
		assertThat(target.resolve("app/src/main/java/Main.kt").readText()).isEqualTo("fun main() {}")
		assertThat(source.resolve("app/src/main/java/Main.kt").readText()).isEqualTo("fun main() {}")
	}

	@Test
	fun `the IDE's own cache folders are left out of the copy`() {
		val source = project("App")
		source.resolve("$PROJECT_CACHE_DIR_NAME/editor/openedFiles.json").apply { parentFile.mkdirs() }.writeText("{}")
		source.resolve("$LEGACY_PROJECT_CACHE_DIR_NAME/editor/openedFiles.json").apply { parentFile.mkdirs() }.writeText("{}")
		val target = File(source.parentFile, "App copy")

		duplicateProjectDirectory(source, target)

		assertThat(target.resolve(PROJECT_CACHE_DIR_NAME).exists()).isFalse()
		assertThat(target.resolve(LEGACY_PROJECT_CACHE_DIR_NAME).exists()).isFalse()
		assertThat(target.resolve("settings.gradle.kts").exists()).isTrue()
	}

	@Test
	fun `a link is copied as a link, not as the files it points to`() {
		val outside = tempFolder.newFolder("elsewhere").apply { resolve("big.bin").writeText("outside") }
		val source = project("App")
		Files.createSymbolicLink(source.resolve("shared").toPath(), outside.toPath())
		val target = File(source.parentFile, "App copy")

		duplicateProjectDirectory(source, target)

		val copiedLink = target.resolve("shared").toPath()
		assertThat(Files.isSymbolicLink(copiedLink)).isTrue()
		assertThat(Files.readSymbolicLink(copiedLink)).isEqualTo(outside.toPath())
	}

	@Test
	fun `an existing folder with the new name is never written into`() {
		val source = project("App")
		val existing = tempFolder.newFolder("projects", "Taken").apply { resolve("keep.txt").writeText("keep") }

		assertThrows(FileAlreadyExistsException::class.java) { duplicateProjectDirectory(source, existing) }

		assertThat(relativeTree(existing)).containsExactly("keep.txt")
	}

	@Test
	fun `a copy that fails part way leaves nothing behind`() {
		val source = project("App")
		val unreadable = source.resolve("app/secret.txt").apply { writeText("secret") }
		check(unreadable.setReadable(false)) { "Cannot make $unreadable unreadable" }
		val target = File(source.parentFile, "App copy")

		try {
			assertThrows(IOException::class.java) { duplicateProjectDirectory(source, target) }
		} finally {
			unreadable.setReadable(true)
		}

		assertThat(target.exists()).isFalse()
	}

	private fun project(name: String): File =
		tempFolder.newFolder("projects", name).apply {
			resolve("settings.gradle.kts").writeText("rootProject.name = \"$name\"")
			resolve("app/src/main/java/Main.kt").apply { parentFile.mkdirs() }.writeText("fun main() {}")
			resolve("app/src/main/res/values").mkdirs()
		}

	private fun relativeTree(root: File): List<String> =
		root
			.walkTopDown()
			.filter { it != root }
			.map { it.relativeTo(root).path }
			.toList()
}
