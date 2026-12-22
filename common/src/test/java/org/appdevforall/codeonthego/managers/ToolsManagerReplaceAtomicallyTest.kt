package org.appdevforall.codeonthego.managers

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class ToolsManagerReplaceAtomicallyTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private fun target(): File = File(tempFolder.root, "plugin/cogo-plugin.jar")

	private fun part(): File = File(target().parentFile, "cogo-plugin.jar.part")

	@Test
	fun `writes a missing file and its parent directory`() {
		assertThat(ToolsManager.replaceAtomically(ByteArrayInputStream("new".toByteArray()), target())).isTrue()

		assertThat(target().readText()).isEqualTo("new")
		assertThat(part().exists()).isFalse()
	}

	@Test
	fun `replaces an existing file`() {
		target().parentFile!!.mkdirs()
		target().writeText("old")

		assertThat(ToolsManager.replaceAtomically(ByteArrayInputStream("new".toByteArray()), target())).isTrue()

		assertThat(target().readText()).isEqualTo("new")
		assertThat(part().exists()).isFalse()
	}

	@Test
	fun `a failed copy leaves the previous file in place`() {
		target().parentFile!!.mkdirs()
		target().writeText("old")
		val failing =
			object : InputStream() {
				override fun read(): Int = throw IOException("disk full")
			}

		assertThrows(IOException::class.java) { ToolsManager.replaceAtomically(failing, target()) }

		assertThat(target().readText()).isEqualTo("old")
	}
}
