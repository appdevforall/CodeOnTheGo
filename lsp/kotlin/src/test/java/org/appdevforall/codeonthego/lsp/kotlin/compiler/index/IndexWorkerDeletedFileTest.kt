package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.sentry.Sentry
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
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.backingFilePath
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

internal class IndexWorkerDeletedFileTest : KtLspTest() {
	private val backing = InMemoryIndex(JvmSymbolDescriptor)
	private val sourceIndex =
		object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
			override fun visibleSourceIds(): Collection<String>? = null
		}
	private val fileIndex = KtFileMetadataIndex(InMemoryIndex(KtFileMetadataDescriptor))

	private fun createSource(
		name: String,
		function: String,
	) = env.createSourceFile(moduleSpecs.first().name, name, "package p\n\nfun $function() = 0\n")

	private fun delete(name: String) = Files.delete(env.sourceRoots.first().resolve(name))

	/** Runs a worker over [files] in order, until its queue is drained. */
	private fun work(
		vararg files: VirtualFile,
		command: (VirtualFile) -> IndexCommand,
	): Unit =
		runBlocking {
			val worker =
				IndexWorker(
					project = env.project,
					queue = WorkerQueue(),
					fileIndex = fileIndex,
					sourceIndex = sourceIndex,
					scope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
					resolvesTo = env.ktSymbolIndex::resolvesTo,
					diskCopy = env.ktSymbolIndex::diskCopyForIndexing,
				)
			files.forEach { worker.submitCommand(command(it)) }
			worker.submitCommand(IndexCommand.Stop)
			withTimeout(20_000) { worker.start() }
		}

	/** Queues a file that is deleted before the worker reaches it, then one that is not. */
	private fun run(command: (VirtualFile) -> IndexCommand) {
		val gone = createSource("Gone.kt", "gone").virtualFile
		val kept = createSource("Kept.kt", "kept").virtualFile
		delete("Gone.kt")
		work(gone, kept, command = command)
	}

	private fun scannedFileNames() = fileIndex.getFilePathsForPackage("p").map { it.substringAfterLast('/') }.toList()

	private fun index(ktFile: KtFile): Boolean =
		runBlocking {
			indexSourceFile(env.project, ktFile, fileIndex, sourceIndex, ICancelChecker.Default(), env.ktSymbolIndex::resolvesTo)
		}

	private fun assertIndexesNothingUnreported(ktFile: KtFile) {
		mockkStatic(Sentry::class)
		try {
			assertThat(index(ktFile)).isFalse()
			assertThat(sourceIndex.findByPrefix("").toList()).isEmpty()
			verify(exactly = 0) { Sentry.captureException(any()) }
		} finally {
			unmockkStatic(Sentry::class)
		}
	}

	private fun withMockedMetadata(block: () -> Unit) {
		val facade = "org.appdevforall.codeonthego.lsp.kotlin.compiler.index.SourceFileIndexerKt"
		mockkStatic(facade)
		mockkStatic(Sentry::class)
		try {
			block()
		} finally {
			unmockkStatic(Sentry::class)
			unmockkStatic(facade)
		}
	}

	private fun withFailingMetadata(
		failure: Throwable,
		block: () -> Unit,
	) = withMockedMetadata {
		every { any<KtFile>().toMetadata(any(), any()) } throws failure
		block()
	}

	@Test
	fun `scan skips a deleted file and goes on`() {
		run { IndexCommand.ScanSourceFile(it) }

		assertThat(scannedFileNames()).containsExactly("Kept.kt")
	}

	// A deleted file may be dropped before its metadata is read, so this fails the read itself.
	@Test
	fun `scan reports a file it cannot read and goes on`() {
		val broken = createSource("Broken.kt", "broken").virtualFile
		val kept = createSource("Kept.kt", "kept").virtualFile
		val failure = IOException("EIO")

		withMockedMetadata {
			every { any<KtFile>().toMetadata(any(), any()) } answers {
				if (firstArg<KtFile>().name == "Broken.kt") throw failure else callOriginal()
			}

			work(broken, kept) { IndexCommand.ScanSourceFile(it) }

			assertThat(scannedFileNames()).containsExactly("Kept.kt")
			verify(exactly = 1) { Sentry.captureException(failure) }
		}
	}

	@Test
	fun `index pass skips a deleted file and goes on`() {
		run { IndexCommand.IndexSourceFile(it) }

		assertThat(sourceIndex.findByPrefix("").map { it.shortName }.toList()).containsExactly("kept")
	}

	@Test
	fun `indexing a deleted file writes nothing and reports nothing`() {
		val gone = createSource("Gone.kt", "gone")
		delete("Gone.kt")

		assertIndexesNothingUnreported(gone)
	}

	// An edit indexes an in-memory copy, so the read that fails is the timestamp of the file backing it.
	@Test
	fun `indexing an edit of a deleted file writes nothing and reports nothing`() {
		createSource("Gone.kt", "gone")
		val edited =
			env.project.read {
				KtPsiFactory(env.project).createFile("Gone.kt", "package p\n\nfun edited() = 0\n")
			}
		edited.backingFilePath = env.sourceRoots.first().resolve("Gone.kt")
		delete("Gone.kt")

		assertIndexesNothingUnreported(edited)
	}

	@Test
	fun `an error other than a missing file is skipped and reported`() {
		val file = createSource("Unreadable.kt", "unreadable")
		val failure = IOException("EIO")

		withFailingMetadata(failure) {
			assertThat(index(file)).isFalse()
			verify(exactly = 1) { Sentry.captureException(failure) }
		}
	}

	@Test
	fun `cancellation is not swallowed`() {
		val file = createSource("Cancelled.kt", "cancelled")

		withFailingMetadata(CancellationException("stop")) {
			assertThrows(CancellationException::class.java) { index(file) }
		}
	}
}
