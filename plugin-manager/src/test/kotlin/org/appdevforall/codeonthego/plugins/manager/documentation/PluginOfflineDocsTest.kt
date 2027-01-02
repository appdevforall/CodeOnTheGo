package org.appdevforall.codeonthego.plugins.manager.documentation

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginOfflineDocsTest {
	@get:Rule
	val temp = TemporaryFolder()

	@Test
	fun aPluginWithAReadmeAndDocsOffersBoth() {
		val cgp = cgp("assets/cgp-readme.md" to "# Hi", "assets/docs/index.html" to "<p>Docs</p>")

		assertThat(PluginOfflineDocs.read(cgp)).isEqualTo(PluginOfflineDocs(hasReadme = true, hasDocumentation = true))
	}

	@Test
	fun aPluginWithoutThemOffersNeither() {
		val cgp = cgp("assets/cgp-build.properties" to "name=x", "assets/docs/notes.html" to "<p>Notes</p>")

		assertThat(PluginOfflineDocs.read(cgp)).isEqualTo(PluginOfflineDocs(hasReadme = false, hasDocumentation = false))
	}

	@Test
	fun extractingWritesTheReadmeAndTheWholeDocsTreeOnly() {
		val cgp =
			cgp(
				"assets/cgp-readme.md" to "# Hi",
				"assets/docs/index.html" to "<p>Docs</p>",
				"assets/docs/css/walkthrough.css" to "body {}",
				"assets/other.txt" to "not docs",
				"classes.dex" to "dex",
			)
		val dir = temp.newFolder("out")

		PluginOfflineDocs.extract(cgp, dir)

		assertThat(
			dir
				.walk()
				.filter { it.isFile }
				.map { it.relativeTo(dir).invariantSeparatorsPath }
				.toList(),
		).containsExactly("README.md", "docs/index.html", "docs/css/walkthrough.css")
		assertThat(File(dir, PluginOfflineDocs.README_FILE).readText()).isEqualTo("# Hi")
		assertThat(File(dir, PluginOfflineDocs.DOCUMENTATION_INDEX_FILE).readText()).isEqualTo("<p>Docs</p>")
	}

	@Test
	fun extractingAgainLeavesNothingFromAnOlderVersion() {
		val dir = temp.newFolder("out")
		PluginOfflineDocs.extract(cgp("assets/docs/index.html" to "old", "assets/docs/removed.html" to "old"), dir)

		PluginOfflineDocs.extract(cgp("assets/docs/index.html" to "new"), dir)

		assertThat(File(dir, "docs/removed.html").exists()).isFalse()
		assertThat(File(dir, PluginOfflineDocs.DOCUMENTATION_INDEX_FILE).readText()).isEqualTo("new")
	}

	@Test
	fun extractingRefusesAnEntryThatLeavesTheTargetDirectory() {
		val cgp = cgp("assets/docs/index.html" to "<p>Docs</p>", "assets/docs/../../../escaped.txt" to "x")
		val dir = temp.newFolder("parent", "out")

		assertThrows(IOException::class.java) { PluginOfflineDocs.extract(cgp, dir) }
		assertThat(File(temp.root, "escaped.txt").exists()).isFalse()
		assertThat(File(temp.root, "parent/escaped.txt").exists()).isFalse()
	}

	private fun cgp(vararg entries: Pair<String, String>): File {
		val file = temp.newFile()
		ZipOutputStream(file.outputStream()).use { zip ->
			for ((name, text) in entries) {
				zip.putNextEntry(ZipEntry(name))
				zip.write(text.toByteArray())
				zip.closeEntry()
			}
		}
		return file
	}
}
