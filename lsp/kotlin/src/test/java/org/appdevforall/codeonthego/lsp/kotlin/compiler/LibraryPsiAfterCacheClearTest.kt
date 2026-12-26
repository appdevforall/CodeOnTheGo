package org.appdevforall.codeonthego.lsp.kotlin.compiler

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.zipfs2.listing.JarListingCache
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.jetbrains.kotlin.com.intellij.diagnostic.PluginException
import org.jetbrains.kotlin.com.intellij.psi.JavaPsiFacade
import org.jetbrains.kotlin.com.intellij.psi.PsiClass
import org.jetbrains.kotlin.com.intellij.psi.PsiInvalidElementAccessException
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.util.PsiUtilCore
import org.junit.Test
import java.nio.file.Path

/** ADFA-5709: closing a project clears the shared JAR listings while an analysis may still hold library PSI. */
class LibraryPsiAfterCacheClearTest : KtLspTest() {
	private fun libraryClass(): PsiClass =
		JavaPsiFacade
			.getInstance(env.project)
			.findClass("kotlin.jvm.internal.Intrinsics", GlobalSearchScope.allScope(env.project))!!

	@Test
	fun `library psi stays valid when the shared listings are cleared`() {
		env.project.read {
			val psi = libraryClass()
			assertThat(psi.containingFile.virtualFile.path).contains("!/")

			JarListingCache.SHARED.clear()

			PsiUtilCore.ensureValid(psi)
			assertThat(psi.methods).isNotEmpty()
		}
	}

	@Test
	fun `using invalid library psi names the problem instead of throwing a NullPointerException`() {
		env.project.read {
			val psi = libraryClass()
			val jar =
				psi.containingFile.virtualFile.path
					.substringBefore("!/")

			JarListingCache.SHARED.invalidate(Path.of(jar))
			val failure = runCatching { PsiUtilCore.ensureValid(psi) }.exceptionOrNull()

			assertThat(failure).isInstanceOf(PluginException::class.java)
			assertThat(failure!!.cause).isInstanceOf(PsiInvalidElementAccessException::class.java)
		}
	}
}
