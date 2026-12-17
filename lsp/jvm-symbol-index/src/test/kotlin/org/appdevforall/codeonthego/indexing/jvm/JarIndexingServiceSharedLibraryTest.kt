package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.indexing.util.IndexingEvent
import org.appdevforall.codeonthego.indexing.util.IndexingProgressListener
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Collections

/** A library two projects reach through different paths is scanned once. */
@RunWith(RobolectricTestRunner::class)
class JarIndexingServiceSharedLibraryTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val scans = Collections.synchronizedList(mutableListOf<String>())

	@Volatile
	private var jars = emptySet<String>()

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	private fun lib(
		dir: String,
		entryTime: Long,
	) = writeClassesJar(File(temp.root, "$dir/lib.jar"), "p/Aa", entryTime = entryTime).absolutePath

	private fun JvmSymbolIndex.sourceIdsOf(path: String) = findTopLevelClassesNamed("Aa", listOf(path)).map { it.sourceId }.toList()

	@Test
	fun `two JARs whose classes match are scanned once and each reports its own path`() {
		val a = lib("p1", FIXTURE_ENTRY_TIME)
		val b = lib("p2", FIXTURE_ENTRY_TIME + 86_400_000L)
		jars = setOf(a, b)

		TestService().use { service ->
			val index = service.refreshAndAwait()

			assertThat(scans).hasSize(1)
			assertThat(index.sourceIdsOf(a)).containsExactly(a)
			assertThat(index.sourceIdsOf(b)).containsExactly(b)
		}
	}

	@Test
	fun `a library indexed for one project is visible to the next with no scan`() {
		val a = lib("p1", FIXTURE_ENTRY_TIME)
		val b = lib("p2", FIXTURE_ENTRY_TIME + 86_400_000L)
		jars = setOf(a)

		TestService().use { service ->
			val index = service.refreshAndAwait()
			jars = setOf(b)
			runBlocking { service.refresh().join() }

			assertThat(scans).hasSize(1)
			assertThat(index.sourceIdsOf(b)).containsExactly(b)
			assertThat(index.sourceIdsOf(a)).isEmpty()
		}
	}

	private fun TestService.refreshAndAwait(): JvmSymbolIndex {
		val registry = IndexRegistry()
		runBlocking {
			initialize(registry)
			refresh().join()
		}
		return registry.require(KEY)
	}

	private inner class TestService :
		JarIndexingService(
			context,
			IndexingProgressTracker(),
			workspaceSupplier = { mockk<Workspace>() },
			indexFactory = { c, d, n, l ->
				val backing =
					SQLiteIndex(
						descriptor = JvmSymbolDescriptor,
						context = c,
						dbName = d,
						formatVersion = JvmSymbolIndex.FORMAT_VERSION,
						name = n,
						lifetime = l,
						contentIdentity = true,
					)
				val indexer = BackgroundIndexer(backing)
				indexer.progressListener =
					IndexingProgressListener { sourceId, event -> if (event is IndexingEvent.Started) scans += sourceId }
				JvmSymbolIndex(backing, indexer)
			},
		) {
		override val id = "jar-indexing-service-shared-library-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = "jar-indexing-service-shared-library-test-index"

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_shared_library_test.db"
		val KEY = IndexKey<JvmSymbolIndex>("jar-indexing-service-shared-library-test")
	}
}
