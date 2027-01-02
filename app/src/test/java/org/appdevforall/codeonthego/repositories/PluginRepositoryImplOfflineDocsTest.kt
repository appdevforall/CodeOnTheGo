package org.appdevforall.codeonthego.repositories

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.documentation.PluginOfflineDocs
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
class PluginRepositoryImplOfflineDocsTest {
	@get:Rule
	val temp = TemporaryFolder()

	@Test
	fun theReadmeIsShownAsAPageThatFitsAPhoneScreen() =
		runTest {
			val docs = temp.newFolder("docs")
			File(docs, PluginOfflineDocs.README_FILE).writeText("# Python Tools\n\n```\npip install flask\n```\n")

			val page = repository(docs).prepareReadmePage(ID).getOrThrow()

			assertThat(page.parentFile).isEqualTo(docs)
			val html = page.readText()
			assertThat(html).contains("<h1>Python Tools</h1>")
			assertThat(html).contains("<pre><code>pip install flask\n</code></pre>")
			assertThat(html).contains("""<meta name="viewport" content="width=device-width, initial-scale=1">""")
		}

	@Test
	fun theDocumentationOpensAtItsIndexPage() =
		runTest {
			val docs = temp.newFolder("docs")
			File(docs, PluginOfflineDocs.DOCUMENTATION_INDEX_FILE).apply { parentFile!!.mkdirs() }.writeText("<p>Docs</p>")

			val page = repository(docs).prepareDocumentationPage(ID).getOrThrow()

			assertThat(page).isEqualTo(File(docs, "docs/index.html"))
		}

	@Test
	fun aPluginWithoutAReadmeFailsRatherThanShowingAnEmptyPage() =
		runTest {
			val result = repository(temp.newFolder("docs")).prepareReadmePage(ID)

			assertThat(result.exceptionOrNull()).isInstanceOf(FileNotFoundException::class.java)
		}

	@Test
	fun aPluginThatIsNotLoadedHasNoDocsToOpen() =
		runTest {
			val manager = mockk<PluginManager> { every { extractOfflineDocs(ID) } returns null }

			val result = PluginRepositoryImpl({ manager }, temp.newFolder("plugins")).prepareDocumentationPage(ID)

			assertThat(result.isFailure).isTrue()
		}

	private fun repository(extractedDocs: File): PluginRepositoryImpl {
		val manager = mockk<PluginManager> { every { extractOfflineDocs(ID) } returns extractedDocs }
		return PluginRepositoryImpl({ manager }, temp.newFolder("plugins"))
	}

	private companion object {
		const val ID = "org.example.plugin"
	}
}
