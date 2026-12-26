package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.indexing.IndexSessionLifetime
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.ContentAddressedSources
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.PathRecord
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.service.IndexingState
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.memprof.Memprof
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** A [JarIndexingService.refresh] pass reports its submitted JARs to the tracker, and always closes. */
@RunWith(RobolectricTestRunner::class)
class JarIndexingServiceProgressTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val tracker = IndexingProgressTracker()

	@After
	fun tearDown() {
		Memprof.sink = null
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `a refresh counts each JAR it submits while its pass is open`() {
		val service = TestService(jars = setOf(jar("a.jar"), jar("b.jar")))

		service.refreshAndAwait()

		assertThat((service.stateWhileCompleting as? IndexingState.Indexing)?.total).isEqualTo(2)
	}

	@Test
	fun `a refresh counts every changed JAR and links them in one call, not one per JAR`() {
		val backing =
			CountingIndex(
				SQLiteIndex(
					descriptor = JvmSymbolDescriptor,
					context = context,
					dbName = DB_NAME,
					formatVersion = JvmSymbolIndex.FORMAT_VERSION,
					name = INDEX_NAME,
					contentIdentity = true,
				),
			)
		val gate = CompletableDeferred<Unit>()
		var linksBeforePrune = -1
		var recordReadsBeforePrune = -1
		val service =
			TestService(
				jars = setOf(jar("a.jar"), jar("b.jar"), jar("c.jar")),
				onComplete = {
					// Taken before the prune, which reads the records again.
					linksBeforePrune = backing.linkCalls
					recordReadsBeforePrune = backing.recordCalls
					gate.await()
				},
				indexFactory = { _, _, _, _ -> JvmSymbolIndex(backing, BackgroundIndexer(backing)) },
			)

		val counted =
			service.use {
				runBlocking {
					it.initialize(IndexRegistry())
					val pass = it.refresh()
					val counted =
						withTimeoutOrNull(30_000) {
							tracker.state.first { state -> (state as? IndexingState.Indexing)?.total == 3 }
						}
					gate.complete(Unit)
					pass.join()
					counted
				}
			}

		assertThat(counted).isNotNull()
		assertThat(linksBeforePrune).isEqualTo(1)
		assertThat(recordReadsBeforePrune).isEqualTo(1)
	}

	@Test
	fun `the state is Idle once a refresh finishes`() {
		val service = TestService(jars = setOf(jar("a.jar")))

		service.refreshAndAwait()

		assertThat(tracker.state.value).isEqualTo(IndexingState.Idle)
	}

	@Test
	fun `a refresh that throws after submitting still returns the state to Idle`() {
		val service = TestService(jars = setOf(jar("a.jar")), onComplete = { error("optimize failed") })

		service.refreshAndAwait()

		assertThat(tracker.state.value).isEqualTo(IndexingState.Idle)
	}

	@Test
	fun `a refresh cancelled after submitting still returns the state to Idle`() {
		val completing = CompletableDeferred<Unit>()
		val service =
			TestService(jars = setOf(jar("a.jar")), onComplete = {
				completing.complete(Unit)
				awaitCancellation()
			})

		service.use {
			runBlocking {
				it.initialize(IndexRegistry())
				val pass = it.refresh()
				completing.await()
				pass.cancel()
				pass.join()
			}
		}

		assertThat(tracker.state.value).isEqualTo(IndexingState.Idle)
	}

	@Test
	fun `a pass of a service other than the library one records no Memprof phase`() {
		val sink = RecordingMemprofSink()
		Memprof.sink = sink
		val service = TestService(jars = setOf(jar("a.jar")))

		service.refreshAndAwait()

		assertThat(sink.phases).isEmpty()
	}

	private fun TestService.refreshAndAwait() {
		use {
			runBlocking {
				it.initialize(IndexRegistry())
				it.refresh().join()
			}
		}
	}

	private fun jar(name: String): String =
		File(temp.root, name)
			.apply { writeBytes(ByteArray(1)) }
			.absolutePath

	/** Counts the pass's link and path-record reads, so a per-JAR call shows up as a count above one. */
	private class CountingIndex(
		private val backing: SQLiteIndex<JvmSymbol>,
	) : Index<JvmSymbol> by backing,
		ContentAddressedSources by backing {
		var linkCalls = 0
		var recordCalls = 0

		override suspend fun linkPaths(
			links: Collection<PathLink>,
			now: Long,
		): Set<String> {
			linkCalls++
			return backing.linkPaths(links, now)
		}

		override suspend fun pathRecords(): Map<String, PathRecord> {
			recordCalls++
			return backing.pathRecords()
		}
	}

	private inner class TestService(
		private val jars: Set<String>,
		private val onComplete: suspend () -> Unit = {},
		indexFactory: (Context, String, String, IndexSessionLifetime?) -> JvmSymbolIndex = { c, d, n, l ->
			JvmSymbolIndex.createSqliteIndex(c, d, n, l, contentIdentity = true)
		},
	) : JarIndexingService(context, tracker, workspaceSupplier = { mockk<Workspace>() }, indexFactory = indexFactory) {
		var stateWhileCompleting: IndexingState? = null

		override val id = "jar-indexing-service-progress-test"
		override val indexKey = IndexKey<JvmSymbolIndex>("jar-indexing-service-progress-test")
		override val dbName = DB_NAME
		override val indexName = INDEX_NAME

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars

		override suspend fun completePass(
			jobs: List<Job>,
			newlyCounted: Int,
		) {
			stateWhileCompleting = tracker.state.value
			onComplete()
			super.completePass(jobs, newlyCounted)
		}
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_progress_test.db"
		const val INDEX_NAME = "jar-indexing-service-progress-test-index"
	}
}
