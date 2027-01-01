package org.appdevforall.codeonthego.lsp.kotlin

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.lsp.models.FormatCodeParams
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * The server reaches the compiler side only through [KotlinPayload] (ADFA-7712), so a server that
 * formats code or shuts down must never build a backend. Building once per layout and closing the
 * backend on shutdown are CompilerSession's, covered by CompilerSessionTest.
 */
@RunWith(RobolectricTestRunner::class)
class KotlinLanguageServerPayloadTest {
	private val payload = FakePayload()
	private var server: KotlinLanguageServer? = null

	@After
	fun tearDown() {
		server?.shutdown()
	}

	@Test
	fun `constructing and shutting down the server builds no backend`() {
		KotlinLanguageServer(payload).shutdown()

		assertThat(payload.createBackendCalls.get()).isEqualTo(0)
	}

	@Test
	fun `formatCode returns the payload's result and builds no backend`() {
		val server = KotlinLanguageServer(payload).also { this.server = it }

		val result = server.formatCode(FormatCodeParams("fun main() {}"))

		assertThat(result).isSameInstanceAs(payload.formatResult)
		assertThat(payload.formatCalls.get()).isEqualTo(1)
		assertThat(payload.createBackendCalls.get()).isEqualTo(0)
	}

	private class FakePayload : KotlinPayload {
		val createBackendCalls = AtomicInteger()
		val formatCalls = AtomicInteger()
		val formatResult = CodeFormatResult()

		override fun createBackend(
			workspace: Workspace,
			layout: KotlinModuleLayout,
			manager: IndexingServiceManager,
			intellijPluginRoot: Path,
		): KotlinBackend {
			createBackendCalls.incrementAndGet()
			throw UnsupportedOperationException("no backend in this test")
		}

		override fun format(content: CharSequence): CodeFormatResult {
			formatCalls.incrementAndGet()
			return formatResult
		}

		override fun importCandidates(
			env: Any,
			file: Path,
			referenceName: String,
		): ImportCandidates = throw UnsupportedOperationException()

		override fun nullSafetyVariants(
			env: Any,
			file: Path,
			startOffset: Int,
			endOffset: Int,
		): List<NullSafetyVariant> = throw UnsupportedOperationException()
	}
}
