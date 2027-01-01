package org.appdevforall.codeonthego.lsp.kotlin.payload

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.appdevforall.codeonthego.lsp.kotlin.KotlinBackend
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.InlineRefusal
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Paths

class GuardedKotlinBackendTest {
	private val linkageErrors = mutableListOf<LinkageError>()
	private val delegate = mockk<KotlinBackend>()
	private var failed = false
	private val backend = GuardedKotlinBackend(delegate, { failed }) { linkageErrors += it }

	@Test
	fun `a linkage error returns each method's fallback and is reported once per call`() {
		every { delegate.complete(any()) } throws NoClassDefFoundError("org/jetbrains/kotlin/A")
		every { delegate.inlineVariablePlan(any(), any(), any(), any()) } throws NoClassDefFoundError("org/jetbrains/kotlin/B")

		assertThat(backend.complete(mockk())).isSameInstanceAs(CompletionResult.EMPTY)
		val plan = backend.inlineVariablePlan(Paths.get("A.kt"), 0, 1, mockk<ICancelChecker>())

		assertThat(plan.refusal).isEqualTo(InlineRefusal.CouldNotAnalyse)
		assertThat(linkageErrors).hasSize(2)
	}

	@Test
	fun `after a failure only close reaches the delegate`() {
		every { delegate.close() } just runs
		failed = true

		assertThat(backend.complete(mockk())).isSameInstanceAs(CompletionResult.EMPTY)
		backend.onFileOpen(Paths.get("A.kt"))
		backend.close()

		verify(exactly = 0) { delegate.complete(any()) }
		verify(exactly = 0) { delegate.onFileOpen(any()) }
		verify(exactly = 1) { delegate.close() }
	}

	@Test
	fun `other throwables pass through`() {
		every { delegate.complete(any()) } throws IllegalStateException("bug")

		assertThrows(IllegalStateException::class.java) { backend.complete(mockk()) }
		assertThat(linkageErrors).isEmpty()
	}
}
