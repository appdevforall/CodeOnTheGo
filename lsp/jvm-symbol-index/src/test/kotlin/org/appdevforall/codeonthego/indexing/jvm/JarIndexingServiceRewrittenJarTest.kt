package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A JAR that Gradle rewrites after the pass read its identity, but before the scan opens it, must not
 * have its new classes stored under the old identity, which other paths with the old content show.
 */
@RunWith(RobolectricTestRunner::class)
class JarIndexingServiceRewrittenJarTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()

	@Volatile
	private var jars = emptySet<String>()

	/** Rewrites the scanned JAR with other classes once, between the pass's identify and its scan. */
	private val rewriteBeforeFirstScan = AtomicBoolean(true)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	private fun JvmSymbolIndex.classesAt(path: String) = listOf("Aa", "Zz").filter { findTopLevelClassesNamed(it, listOf(path)).any() }

	@Test
	fun `classes of a JAR rewritten before its scan are not stored under its old identity`() {
		// a sorts first, so the pass scans the shared identity through a.
		val a = writeClassesJar(File(temp.root, "a/lib.jar"), "p/Aa").absolutePath
		val b = writeClassesJar(File(temp.root, "b/lib.jar"), "p/Aa", entryTime = FIXTURE_ENTRY_TIME + 86_400_000L).absolutePath
		jars = setOf(a, b)

		TestService().use { service ->
			val registry = IndexRegistry()
			runBlocking {
				service.initialize(registry)
				service.refresh().join()
			}
			val index = registry.require(KEY)

			assertThat(index.classesAt(b)).doesNotContain("Zz")

			// The next pass sees a's new stat, links a to its new identity and indexes both.
			runBlocking { service.refresh().join() }

			assertThat(index.classesAt(b)).containsExactly("Aa")
			assertThat(index.classesAt(a)).containsExactly("Zz")
		}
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
				JvmSymbolIndex(backing, BackgroundIndexer(backing))
			},
		) {
		override fun scanJar(
			jarPath: Path,
			sourceId: String,
			identity: String,
			onClassFile: (() -> Unit)?,
		): Flow<JvmSymbol> {
			if (rewriteBeforeFirstScan.getAndSet(false)) {
				val jar = jarPath.toFile()
				writeClassesJar(jar, "p/Zz")
				jar.setLastModified(jar.lastModified() + 10_000L)
			}
			return super.scanJar(jarPath, sourceId, identity, onClassFile)
		}

		override val id = "jar-indexing-service-rewritten-jar-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = "jar-indexing-service-rewritten-jar-test-index"

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_rewritten_jar_test.db"
		val KEY = IndexKey<JvmSymbolIndex>("jar-indexing-service-rewritten-jar-test")
	}
}
