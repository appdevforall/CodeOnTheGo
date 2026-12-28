package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.indexing.InMemoryIndex
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadata
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataDescriptor
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.junit.Test
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
			val backing = InMemoryIndex(JvmSymbolDescriptor)
			val symbols =
				object : JvmSymbolIndex(backing, BackgroundIndexer(backing)) {
					override fun visibleSourceIds(): Collection<String>? = null

					override fun setActiveSources(sourceIds: Set<String>) {
						scannerStuck.countDown()
						releaseScanner.await()
					}
				}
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

	private companion object {
		const val QUEUED_FILES = 30
		const val READ_DELAY_MILLIS = 20L
	}
}
