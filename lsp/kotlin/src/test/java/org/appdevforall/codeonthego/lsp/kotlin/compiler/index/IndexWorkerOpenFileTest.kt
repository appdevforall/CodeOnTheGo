package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.indexing.InMemoryIndex
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataDescriptor
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.After
import org.junit.Test
import java.nio.file.Path

/**
 * A full pass over an open file must not analyse PsiManager's disk copy: FIR resolves the path to the
 * live buffer's parse, so the disk copy's declarations have no FIR ("No fir element was found",
 * ADFA-5763). The refresh that made the live parse queues its own index pass.
 */
internal class IndexWorkerOpenFileTest : KtLspTest() {
	override val enableParserEventSystem = true

	private var openedPath: Path? = null

	@After
	fun closeDoc() {
		openedPath?.let { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
	}

	@Test
	fun `a full pass skips the disk copy of an open file`() = assertDiskCopySkipped { env.ktSymbolIndex.refreshCurrentKtFile(it) }

	@Test
	fun `a full pass skips the disk copy of an open file whose refresh failed`() =
		assertDiskCopySkipped { path ->
			env.ktSymbolIndex.beforeParsedDocumentPublished = { error("forced by test") }
			val refresh = runCatching { env.ktSymbolIndex.refreshCurrentKtFile(path) }
			env.ktSymbolIndex.beforeParsedDocumentPublished = null
			assertThat(refresh.isFailure).isTrue()
		}

	private fun assertDiskCopySkipped(refresh: suspend (Path) -> Unit): Unit =
		runBlocking {
			val onDisk = "package p\n\nfun onDisk() = 0\n"
			val vf = createSourceFile("Main.kt", onDisk).virtualFile
			val path = env.sourceRoots.first().resolve("Main.kt")
			FileManager.onDocumentOpen(DocumentOpenEvent(path, "$onDisk\nfun onlyInBuffer() = 1\n", 1))
			openedPath = path
			refresh(path)

			val backing = InMemoryIndex(JvmSymbolDescriptor)
			val sourceIndex =
				object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
					override fun visibleSourceIds(): Collection<String>? = null
				}
			val worker =
				IndexWorker(
					project = env.project,
					queue = WorkerQueue(),
					fileIndex = KtFileMetadataIndex(InMemoryIndex(KtFileMetadataDescriptor)),
					sourceIndex = sourceIndex,
					scope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
					resolvesTo = env.ktSymbolIndex::resolvesTo,
					diskCopy = env.ktSymbolIndex::diskCopyForIndexing,
				)

			worker.submitCommand(IndexCommand.IndexSourceFile(vf))
			worker.submitCommand(IndexCommand.Stop)
			withTimeout(10_000) { worker.start() }

			assertThat(sourceIndex.findByPrefix("").map { it.shortName }.toList()).isEmpty()
		}
}
