package org.appdevforall.codeonthego.lsp.kotlin.payload

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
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
	private val backend = GuardedKotlinBackend(delegate) { linkageErrors += it }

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
	fun `other throwables pass through`() {
		every { delegate.complete(any()) } throws IllegalStateException("bug")

		assertThrows(IllegalStateException::class.java) { backend.complete(mockk()) }
		assertThat(linkageErrors).isEmpty()
	}
}
