package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.indexing.InMemoryIndex
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadata
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataDescriptor
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class KtSymbolIndexCloseTest : KtLspTest() {
	private val fileIndexReads = AtomicInteger()

	private fun slowFileIndex(): KtFileMetadataIndex {
		val backing = InMemoryIndex(KtFileMetadataDescriptor)
		return KtFileMetadataIndex(
			object : Index<KtFileMetadata> by backing {
				override suspend fun get(key: String): KtFileMetadata? {
					fileIndexReads.incrementAndGet()
					delay(READ_DELAY_MILLIS)
					return backing.get(key)
				}
			},
		)
	}

	private fun jvmIndex(): JvmSymbolIndex {
		val backing = InMemoryIndex(JvmSymbolDescriptor)
		return object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
			override fun visibleSourceIds(): Collection<String>? = null
		}
	}

	@Test
	fun `close stops the worker without draining queued index work`(): Unit =
		runBlocking {
			val path = Paths.get(createSourceFile("Sample.kt", "fun foo() = 1").virtualFile.path)
			val symbols = jvmIndex()
			val index =
				KtSymbolIndex(
					kind = env.ktSymbolIndex.kind,
					project = env.project,
					modules = emptyList(),
					fileIndex = slowFileIndex(),
					sourceIndex = symbols,
					libraryIndex = symbols,
				)
			index.refreshSources()
			repeat(QUEUED_FILES) { index.submitForIndexing(path) }

			index.close()

			assertThat(fileIndexReads.get()).isLessThan(QUEUED_FILES)
		}

	@Test
	fun `close stops the worker even when the scanner does not stop in time`(): Unit =
		runBlocking {
			val path = Paths.get(createSourceFile("Sample.kt", "fun foo() = 1").virtualFile.path)
			val scannerStuck = CountDownLatch(1)
			val releaseScanner = CountDownLatch(1)
			val symbols = stuckJvmIndex(scannerStuck, releaseScanner)
			val index =
				KtSymbolIndex(
					kind = env.ktSymbolIndex.kind,
					project = env.project,
					modules = emptyList(),
					fileIndex = slowFileIndex(),
					sourceIndex = symbols,
					libraryIndex = symbols,
				)
			try {
				index.refreshSources()
				assertThat(scannerStuck.await(5, TimeUnit.SECONDS)).isTrue()
				repeat(QUEUED_FILES) { index.submitForIndexing(path) }

				withTimeoutOrNull(READ_DELAY_MILLIS) { index.close() }
				delay(READ_DELAY_MILLIS * QUEUED_FILES * 3)

				assertThat(fileIndexReads.get()).isLessThan(QUEUED_FILES)
			} finally {
				releaseScanner.countDown()
			}
		}

	@OptIn(UnpinnedKtFileAccess::class)
	@Test
	fun `a request waiting for a queued refresh ends when close times out`() {
		val scannerStuck = CountDownLatch(1)
		val refreshesBusy = CountDownLatch(2)
		val release = CountDownLatch(1)
		val symbols = stuckJvmIndex(scannerStuck, release)
		val index =
			KtSymbolIndex(
				kind = env.ktSymbolIndex.kind,
				project = env.project,
				modules = emptyList(),
				fileIndex = slowFileIndex(),
				sourceIndex = symbols,
				libraryIndex = symbols,
			)
		index.parser = env.ktSymbolIndex.parser
		index.beforeParsedDocumentPublished = {
			refreshesBusy.countDown()
			release.await()
		}
		val paths = listOf("A.kt", "B.kt", "C.kt").map(::openDocument)
		val callers = Executors.newFixedThreadPool(paths.size)
		try {
			index.refreshSources()
			assertThat(scannerStuck.await(5, TimeUnit.SECONDS)).isTrue()
			// Two refreshes fill the pool, so the third waits in its queue.
			val running = paths.take(2).map { path -> callers.submit { index.withLiveKtFile(path) {} } }
			assertThat(refreshesBusy.await(5, TimeUnit.SECONDS)).isTrue()
			val waiter = AtomicReference<Thread>()
			val queued =
				callers.submit<Throwable?> {
					waiter.set(Thread.currentThread())
					runCatching { index.withLiveKtFile(paths.last()) {} }.exceptionOrNull()
				}
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (waiter.get()?.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5)
			assertThat(waiter.get().state).isEqualTo(Thread.State.WAITING)

			runBlocking { withTimeoutOrNull(READ_DELAY_MILLIS) { index.close() } }
			release.countDown()

			assertThat(queued.get(5, TimeUnit.SECONDS)).isInstanceOf(CancellationException::class.java)
			assertThat(index.peekLiveKtFile(paths.last())).isNull()
			running.forEach { it.get(5, TimeUnit.SECONDS) }
		} finally {
			release.countDown()
			callers.shutdownNow()
			paths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
		}
	}

	@Test
	fun `a request after close is cancelled`() {
		val symbols = jvmIndex()
		val index =
			KtSymbolIndex(
				kind = env.ktSymbolIndex.kind,
				project = env.project,
				modules = emptyList(),
				fileIndex = slowFileIndex(),
				sourceIndex = symbols,
				libraryIndex = symbols,
			)
		index.parser = env.ktSymbolIndex.parser
		val path = openDocument("A.kt")
		try {
			runBlocking { index.close() }

			val failure = runCatching { index.withLiveKtFile(path) {} }.exceptionOrNull()

			assertThat(failure).isInstanceOf(CancellationException::class.java)
		} finally {
			FileManager.onDocumentClose(DocumentCloseEvent(path))
		}
	}

	@OptIn(UnpinnedKtFileAccess::class)
	@Test
	fun `a refresh whose waiter was cancelled reads as no cached file`(): Unit =
		runBlocking {
			val symbols = jvmIndex()
			val index =
				KtSymbolIndex(
					kind = env.ktSymbolIndex.kind,
					project = env.project,
					modules = emptyList(),
					fileIndex = slowFileIndex(),
					sourceIndex = symbols,
					libraryIndex = symbols,
				)
			val parsing = CountDownLatch(1)
			val release = CountDownLatch(1)
			index.parser = env.ktSymbolIndex.parser
			index.beforeParsedDocumentPublished = {
				parsing.countDown()
				release.await()
			}
			val path = openDocument("A.kt")
			try {
				// Cancelling a coroutine in await() cancels the shared future itself.
				val waiter = launch(Dispatchers.Default) { index.refreshCurrentKtFile(path) }
				assertThat(parsing.await(5, TimeUnit.SECONDS)).isTrue()
				// The parse can start before the waiter suspends in await().
				delay(READ_DELAY_MILLIS * 5)
				waiter.cancelAndJoin()

				assertThat(index.peekLiveKtFile(path)).isNull()
			} finally {
				release.countDown()
				FileManager.onDocumentClose(DocumentCloseEvent(path))
				index.close()
			}
		}

	@OptIn(UnpinnedKtFileAccess::class)
	@Test
	fun `a refresh that failed is not read as no cached file`() {
		val symbols = jvmIndex()
		val index =
			KtSymbolIndex(
				kind = env.ktSymbolIndex.kind,
				project = env.project,
				modules = emptyList(),
				fileIndex = slowFileIndex(),
				sourceIndex = symbols,
				libraryIndex = symbols,
			)
		index.parser = env.ktSymbolIndex.parser
		index.beforeParsedDocumentPublished = { throw IllegalStateException("parse failed") }
		val path = openDocument("A.kt")
		try {
			assertThat(runCatching { index.withLiveKtFile(path) {} }.isFailure).isTrue()

			// Null would send the indexer to the disk copy while the editor holds newer text.
			val failure = runCatching { index.peekLiveKtFile(path) }.exceptionOrNull()

			assertThat(failure).hasCauseThat().isInstanceOf(IllegalStateException::class.java)
		} finally {
			FileManager.onDocumentClose(DocumentCloseEvent(path))
			runBlocking { index.close() }
		}
	}

	private fun openDocument(name: String): Path {
		val content = "fun foo() = 1"
		createSourceFile(name, content)
		val path = env.sourceRoots.first().resolve(name)
		FileManager.onDocumentOpen(DocumentOpenEvent(path, content, 1))
		return path
	}

	/** An index whose scan blocks, without suspending, until [release]. */
	private fun stuckJvmIndex(
		stuck: CountDownLatch,
		release: CountDownLatch,
	): JvmSymbolIndex {
		val backing = InMemoryIndex(JvmSymbolDescriptor)
		return object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
			override fun visibleSourceIds(): Collection<String>? = null

			override fun setActiveSources(sourceIds: Set<String>) {
				stuck.countDown()
				release.await()
			}
		}
	}

	private companion object {
		const val QUEUED_FILES = 30
		const val READ_DELAY_MILLIS = 20L
	}
}
