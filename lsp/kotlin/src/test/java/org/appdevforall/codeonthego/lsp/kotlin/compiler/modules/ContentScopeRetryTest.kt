package org.appdevforall.codeonthego.lsp.kotlin.compiler.modules

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.TestKtSourceModule
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinContentScopeRefiner
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files

class ContentScopeRetryTest : KtLspTest() {
	private val refinerDisposable = Disposer.newDisposable("ContentScopeRetryTest")

	@After
	fun unregisterRefiner() = Disposer.dispose(refinerDisposable)

	@Test
	fun `content scope is created on the next call after a failed refinement`() {
		val refiner = registerRefiner(failures = 1)
		val module = newModule()

		val failure = assertThrows(RefinementFailure::class.java) { module.contentScope }
		assertThat(failure).hasMessageThat().isEqualTo("refinement 1")

		assertThat(module.contentScope).isSameInstanceAs(module.contentScope)
		assertThat(refiner.calls).isEqualTo(2)
	}

	@Test
	fun `invalidation creates both scopes again`() {
		val refiner = registerRefiner(failures = 0)
		val module = newModule()
		val base = module.baseContentScope
		module.contentScope

		module.invalidateSearchScope()

		module.contentScope
		assertThat(module.baseContentScope).isNotSameInstanceAs(base)
		assertThat(refiner.calls).isEqualTo(2)
	}

	private fun newModule(): TestKtSourceModule {
		val root = Files.createTempDirectory("content-scope-retry").also { it.toFile().deleteOnExit() }
		return TestKtSourceModule(env.project, "retry", setOf(root))
	}

	private fun registerRefiner(failures: Int): FailingRefiner {
		val refiner = FailingRefiner(failures)
		KotlinContentScopeRefiner.EP_NAME.getPoint(env.project).registerExtension(refiner, refinerDisposable)
		return refiner
	}

	private class RefinementFailure(
		message: String,
	) : RuntimeException(message)

	/** Throws on its first [failures] calls, then refines nothing. */
	private class FailingRefiner(
		private val failures: Int,
	) : KotlinContentScopeRefiner {
		var calls = 0
			private set

		override fun getEnlargementScopes(module: KaModule): List<GlobalSearchScope> {
			calls++
			if (calls <= failures) throw RefinementFailure("refinement $calls")
			return emptyList()
		}
	}
}
