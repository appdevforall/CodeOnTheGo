package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.sentry.ScopeCallback
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.indexing.InMemoryIndex
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataDescriptor
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.junit.Test

/**
 * Regression tests for APPDEVFORALL-17R / ADFA-4384:
 * `AssertionError: Project is already disposed` thrown by [IndexWorker] when the IntelliJ
 * [org.jetbrains.kotlin.com.intellij.openapi.project.Project] is disposed while the background
 * index worker is still running and about to call `PsiManager.findFile(project)`.
 */
class IndexWorkerDisposalTest : KtLspTest() {
	private fun jvmIndex(): JvmSymbolIndex {
		val backing = InMemoryIndex(JvmSymbolDescriptor)
		return object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
			override fun visibleSourceIds(): Collection<String>? = null
		}
	}

	private fun fileIndex(): KtFileMetadataIndex = KtFileMetadataIndex(InMemoryIndex(KtFileMetadataDescriptor))

	@Test
	fun `worker stops without crashing when project is already disposed`(): Unit =
		runBlocking {
			// Capture a real VirtualFile while the project is still alive.
			val vf = createSourceFile("Sample.kt", "fun foo() = 1").virtualFile

			val worker =
				IndexWorker(
					project = env.project,
					queue = WorkerQueue(),
					fileIndex = fileIndex(),
					sourceIndex = jvmIndex(),
					scope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
					resolvesTo = env.ktSymbolIndex::resolvesTo,
					diskCopy = env.ktSymbolIndex::diskCopyForIndexing,
				)

			/*
			 * Dispose the project out from under the worker, exactly as happens on LSP shutdown
			 * (env.close() disposes the project via its parent Disposable, the production path).
			 * IntelliJ requires model teardown to run inside a write action.
			 */
			ApplicationManager.getApplication().runWriteAction { env.close() }
			assertThat(env.project.isDisposed).isTrue()

			/*
			 * Pre-fix, processing either command calls PsiManager.findFile on the disposed project
			 * and throws AssertionError("Project is already disposed"). Post-fix, the disposal guard
			 * breaks the loop, so start() returns cleanly instead of throwing.
			 */
			worker.submitCommand(IndexCommand.ScanSourceFile(vf))
			worker.submitCommand(IndexCommand.IndexSourceFile(vf))
			worker.submitCommand(IndexCommand.Stop)

			withTimeout(5_000) { worker.start() }
		}

	/** Runs [onAnalysis] at the first checkpoint inside the analysis, on the analysing thread. */
	private class AnalysisHook(
		private val onAnalysis: (ICancelChecker) -> Unit,
	) : ICancelChecker.Default() {
		private var analysing = false

		override fun invokeOnCancel(listener: () -> Unit) {
			super.invokeOnCancel(listener)
			analysing = true
		}

		override fun abortIfCancelled() {
			if (analysing) {
				analysing = false
				onAnalysis(this)
			}
			super.abortIfCancelled()
		}
	}

	/** Indexes a file whose types need resolving, with [onAnalysis] running mid-analysis and returns what was reported to Sentry. */
	private fun reportedWhile(onAnalysis: (ICancelChecker) -> Unit): List<Throwable> {
		val file = createSourceFile("Sample.kt", "fun foo() = listOf(1).map { it.toString() }")
		val reported = mutableListOf<Throwable>()
		mockkStatic(Sentry::class)
		try {
			every { Sentry.captureException(any()) } answers {
				reported += firstArg<Throwable>()
				SentryId.EMPTY_ID
			}
			every { Sentry.captureException(any(), any<ScopeCallback>()) } answers {
				reported += firstArg<Throwable>()
				SentryId.EMPTY_ID
			}
			runBlocking {
				try {
					indexSourceFile(
						project = env.project,
						ktFile = file,
						fileIndex = fileIndex(),
						symbolsIndex = jvmIndex(),
						cancelChecker = AnalysisHook(onAnalysis),
						resolvesTo = { _, _ -> true },
					)
				} catch (_: CancellationException) {
					// A cancelled pass may also end this way.
				}
			}
		} finally {
			unmockkStatic(Sentry::class)
		}
		return reported
	}

	private fun disposeProject() {
		ApplicationManager.getApplication().runWriteAction { Disposer.dispose(env.project) }
		assertThat(env.project.isDisposed).isTrue()
	}

	@Test
	fun `declarations that fail because the project was disposed mid-analysis are not reported`() {
		assertThat(reportedWhile { disposeProject() }).isEmpty()
	}

	@Test
	fun `a pass that fails because the project was disposed mid-analysis is not reported`() {
		val reported =
			reportedWhile {
				disposeProject()
				throw IllegalStateException("service is gone")
			}

		assertThat(reported).isEmpty()
	}

	@Test
	fun `a pass that fails after it was cancelled is not reported`() {
		// Closing cancels the pass first, and tears services down before isDisposed turns true.
		val reported =
			reportedWhile { checker ->
				checker.cancel()
				throw IllegalStateException("service is gone")
			}

		assertThat(reported).isEmpty()
	}

	@Test
	fun `a pass that fails while the project is open is reported`() {
		val failure = IllegalStateException("real failure")

		assertThat(reportedWhile { throw failure }).containsExactly(failure)
	}
}
