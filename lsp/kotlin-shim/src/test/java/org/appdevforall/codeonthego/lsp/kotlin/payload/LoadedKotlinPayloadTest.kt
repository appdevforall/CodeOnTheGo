package org.appdevforall.codeonthego.lsp.kotlin.payload

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.kotlin.KotlinBackend
import org.appdevforall.codeonthego.lsp.kotlin.KotlinPayload
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LoadedKotlinPayloadTest {
	private val installed = KotlinPayloadFiles.Installed(File("stable.jar"), File("volatile.jar"), emptyList())
	private val pluginRoot = Paths.get("/data/files/kotlin-payload/stable.jar")
	private val delegate = FakePayload()

	private val installCalls = AtomicInteger()
	private val loadCalls = AtomicInteger()
	private val loadFailedCalls = AtomicInteger()
	private val notified = mutableListOf<KotlinPayloadProblem>()

	@Volatile
	private var installResult: () -> KotlinPayloadFiles.Installed = { installed }

	@Volatile
	private var loadResult: () -> LoadedKotlinPayload.Loaded = { LoadedKotlinPayload.Loaded(delegate, pluginRoot) }

	private val payload =
		LoadedKotlinPayload(
			install = {
				installCalls.incrementAndGet()
				installResult()
			},
			load = {
				loadCalls.incrementAndGet()
				loadResult()
			},
			notify = { synchronized(notified) { notified += it } },
			onLoadFailed = { _, _ -> loadFailedCalls.incrementAndGet() },
		)

	private fun createBackend(): KotlinBackend =
		payload.createBackend(
			mockk<Workspace>(),
			mockk<KotlinModuleLayout>(),
			mockk<IndexingServiceManager>(),
			Paths.get("/data/app/base.apk"),
		)

	@Test
	fun `constructing it neither installs nor loads`() {
		assertThat(installCalls.get()).isEqualTo(0)
		assertThat(loadCalls.get()).isEqualTo(0)
	}

	@Test
	fun `createBackend passes the loaded plugin root, not its argument`() {
		createBackend()

		assertThat(delegate.pluginRoots).containsExactly(pluginRoot)
	}

	@Test
	fun `two threads install once`() {
		val bothEntered = CountDownLatch(2)
		installResult = {
			bothEntered.countDown()
			// Without the lock, the second thread reaches install too and releases the latch.
			bothEntered.await(500, TimeUnit.MILLISECONDS)
			installed
		}
		val threads = List(2) { thread { createBackend() } }
		threads.forEach { it.join(5_000) }

		assertThat(installCalls.get()).isEqualTo(1)
		assertThat(loadCalls.get()).isEqualTo(1)
	}

	@Test
	fun `a file-stage problem notifies once and a later install succeeds`() {
		installResult = { throw KotlinPayloadProblemException(KotlinPayloadProblem.Missing) }

		repeat(2) {
			val e = assertThrows(KotlinPayloadUnavailableException::class.java) { createBackend() }
			assertThat(e.problem).isEqualTo(KotlinPayloadProblem.Missing)
		}
		assertThat(notified).containsExactly(KotlinPayloadProblem.Missing)

		installResult = { installed }
		assertThat(createBackend()).isInstanceOf(GuardedKotlinBackend::class.java)
		assertThat(installCalls.get()).isEqualTo(3)
	}

	@Test
	fun `a failed load is final for the process`() {
		loadResult = { throw IllegalStateException("bad dex") }

		val first = assertThrows(KotlinPayloadUnavailableException::class.java) { createBackend() }
		assertThat(first.problem).isInstanceOf(KotlinPayloadProblem.LoadFailed::class.java)
		assertThat(loadFailedCalls.get()).isEqualTo(1)

		assertThrows(KotlinPayloadUnavailableException::class.java) { createBackend() }
		assertThat(installCalls.get()).isEqualTo(1)
		assertThat(loadCalls.get()).isEqualTo(1)
		assertThat(loadFailedCalls.get()).isEqualTo(1)
	}

	@Test
	fun `a linkage error from the delegate is a load failure`() {
		delegate.createBackendError = NoClassDefFoundError("org/jetbrains/kotlin/Missing")

		val e = assertThrows(KotlinPayloadUnavailableException::class.java) { createBackend() }

		assertThat(e.problem).isInstanceOf(KotlinPayloadProblem.LoadFailed::class.java)
		assertThat(notified.single()).isInstanceOf(KotlinPayloadProblem.LoadFailed::class.java)
		assertThat(loadFailedCalls.get()).isEqualTo(1)

		assertThrows(KotlinPayloadUnavailableException::class.java) { createBackend() }
		assertThat(loadCalls.get()).isEqualTo(1)
		assertThat(delegate.createBackendCalls.get()).isEqualTo(1)
	}

	@Test
	fun `format with a failing install returns no edits`() {
		installResult = { throw KotlinPayloadProblemException(KotlinPayloadProblem.Missing) }

		val result = payload.format("fun main() {}")

		assertThat(result.edits).isEmpty()
		assertThat(delegate.formatCalls.get()).isEqualTo(0)
	}

	@Test
	fun `importCandidates before any load returns nothing and does not load`() {
		val result = payload.importCandidates(Any(), Paths.get("A.kt"), "Foo")

		assertThat(result).isEqualTo(ImportCandidates.Found(emptyMap()))
		assertThat(installCalls.get()).isEqualTo(0)
	}

	private class FakePayload : KotlinPayload {
		val pluginRoots = mutableListOf<Path>()
		val createBackendCalls = AtomicInteger()
		val formatCalls = AtomicInteger()

		@Volatile
		var createBackendError: Throwable? = null

		override fun createBackend(
			workspace: Workspace,
			layout: KotlinModuleLayout,
			manager: IndexingServiceManager,
			intellijPluginRoot: Path,
		): KotlinBackend {
			createBackendCalls.incrementAndGet()
			createBackendError?.let { throw it }
			synchronized(pluginRoots) { pluginRoots.add(intellijPluginRoot) }
			return mockk(relaxed = true)
		}

		override fun format(content: CharSequence): CodeFormatResult {
			formatCalls.incrementAndGet()
			return CodeFormatResult()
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
