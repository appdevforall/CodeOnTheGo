package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.indexing.service.IndexingState
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** ADFA-7441: a library CoGo ships prebuilt is imported instead of scanned. */
@RunWith(RobolectricTestRunner::class)
class JarIndexingServicePrebuiltTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val shipped: File get() = File(temp.root, "shipped")
	private val importTemp: File get() = File(temp.root, "import-temp")
	private val opened = mutableListOf<String>()

	@Volatile
	private var jars = emptySet<String>()

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
		context.deleteDatabase(BUILT_DB)
	}

	private val jar: String by lazy { writeClassesJar(File(temp.root, "phone/lib.jar"), "p/Aa").absolutePath }
	private val identity: String by lazy { JarContentIdentity.identityOf(File(jar)) }

	/**
	 * Ships, under [identity], the rows of a JAR holding [classes], exported as the build does. Rows that
	 * differ from the phone's JAR tell an import from a scan.
	 */
	private fun ship(
		identity: String,
		vararg classes: String,
	) {
		val source = writeClassesJar(File(temp.root, "built/lib.jar"), *classes)
		shipped.mkdirs()
		runBlocking {
			SQLiteIndex(
				JvmSymbolDescriptor,
				context,
				BUILT_DB,
				JvmSymbolIndex.FORMAT_VERSION,
				writeSettings = IndexWriteSettings.BULK,
				contentIdentity = true,
			).use { built ->
				built.linkPaths(listOf(PathLink(source.path, "s", identity)), 0L)
				built.insertSource(identity, identity, CombinedJarScanner.scan(source.toPath(), identity))
				built.exportSource(identity, File(shipped, "lib.db"))
			}
		}
	}

	private fun manifest(
		vararg libraries: String,
		format: Int = JvmSymbolIndex.FORMAT_VERSION,
	) = (listOf(PrebuiltLibraries.MANIFEST_HEADER, "format $format") + libraries).joinToString("\n")

	private fun prebuilt(manifest: String): PrebuiltLibraries? =
		PrebuiltLibraries.parse(manifest, JvmSymbolIndex.FORMAT_VERSION, importTemp) { name ->
			opened += name
			File(shipped, name).inputStream()
		}

	private fun JvmSymbolIndex.classesAt(path: String) = findTopLevelClassesInPackage("p", listOf(path)).map { it.shortName }.toSet()

	@Test
	fun `a JAR whose identity is shipped is imported, not scanned, and the temporary copy is deleted`() {
		ship(identity, "p/Zz")
		jars = setOf(jar)

		TestService(prebuilt(manifest("$identity\tlib.db\t1"))).use { service ->
			val index = service.refreshAndAwait()

			assertThat(index.classesAt(jar)).containsExactly("Zz")
			assertThat(opened).containsExactly("lib.db")
			assertThat(runBlocking { index.sourceFingerprint(identity) }).isEqualTo(identity)
		}
		assertThat(importTemp.listFiles().orEmpty()).isEmpty()
	}

	@Test
	fun `a JAR whose identity is not shipped is scanned`() {
		ship("c1:00000000000000000000000000000000", "p/Zz")
		jars = setOf(jar)

		TestService(prebuilt(manifest("c1:00000000000000000000000000000000\tlib.db\t1"))).use { service ->
			assertThat(service.refreshAndAwait().classesAt(jar)).containsExactly("Aa")
			assertThat(opened).isEmpty()
		}
	}

	@Test
	fun `a shipped file that cannot be imported falls back to a scan`() {
		shipped.mkdirs()
		File(shipped, "lib.db").writeText("not a database")
		jars = setOf(jar)

		TestService(prebuilt(manifest("$identity\tlib.db\t1"))).use { service ->
			val index = service.refreshAndAwait()

			assertThat(index.classesAt(jar)).containsExactly("Aa")
			assertThat(runBlocking { index.sourceFingerprint(identity) }).isEqualTo(identity)
		}
		assertThat(importTemp.listFiles().orEmpty()).isEmpty()
	}

	@Test
	fun `an import reports its rows as work done`() {
		// Unreported, an import read as a stalled rate behind the write lock it holds, and the time
		// left as hours (ADFA-7443, seen on the J7 after the index was deleted).
		ship(identity, *Array(30) { "p/C$it" })
		jars = setOf(jar)
		val tracker = IndexingProgressTracker()
		// Keeps the tracker indexing after the import, so its work stays in the state.
		tracker.openPass().track("other", Job(), 100)

		TestService(prebuilt(manifest("$identity\tlib.db\t1000")), tracker).use { it.refreshAndAwait() }

		val state = tracker.state.value as IndexingState.Indexing
		assertThat(state.percent).isGreaterThan(0)
	}

	@Test
	fun `a manifest built at another format is ignored`() {
		assertThat(prebuilt(manifest("$identity\tlib.db\t1", format = JvmSymbolIndex.FORMAT_VERSION - 1))).isNull()
	}

	@Test
	fun `a manifest with another layout is ignored`() {
		assertThat(prebuilt("something else\nformat ${JvmSymbolIndex.FORMAT_VERSION}")).isNull()
	}

	@Test
	fun `the first pass releases the pins of libraries CoGo no longer ships`() {
		ship(identity, "p/Zz")
		val libraries = checkNotNull(prebuilt(manifest("$identity\tlib.db\t1")))
		val dropped = "c1:00000000000000000000000000000000"
		runBlocking {
			SQLiteIndex(
				JvmSymbolDescriptor,
				context,
				DB_NAME,
				JvmSymbolIndex.FORMAT_VERSION,
				name = INDEX_NAME,
				contentIdentity = true,
			).use { old ->
				old.linkPaths(listOf(PathLink("/old/dropped.jar", "s", dropped)), 0L)
				old.insertSource(dropped, dropped, CombinedJarScanner.scan(File(jar).toPath(), dropped))
				old.setPinned(dropped, libraries.bundle + 1)
			}
		}
		jars = setOf(jar)

		TestService(libraries).use { service ->
			val index = service.refreshAndAwait()

			// Nothing left for a second update to release: the pass released it.
			assertThat(runBlocking { index.updatePins(libraries.bundle, setOf(identity)) }).isEqualTo(0)
		}
	}

	@Test
	fun `prebuilt libraries failing to load leave every JAR scanned`() {
		jars = setOf(jar)
		for (error in listOf(IllegalStateException("no assets"), UnsatisfiedLinkError("no brotli"))) {
			TestService(null, loadError = error).use { service ->
				assertThat(service.refreshAndAwait().classesAt(jar)).containsExactly("Aa")
			}
			context.deleteDatabase(DB_NAME)
		}
	}

	@Test
	fun `imports run one at a time, so only one library is decompressed at once`() {
		val active = AtomicInteger()
		val most = AtomicInteger()
		val libraries =
			PrebuiltLibraries.parse(manifest("c1:a\ta.db\t1", "c1:b\tb.db\t1"), JvmSymbolIndex.FORMAT_VERSION, importTemp) {
				most.accumulateAndGet(active.incrementAndGet(), ::maxOf)
				Thread.sleep(200)
				active.decrementAndGet()
				throw IOException("measured")
			}!!
		val index = mockk<JvmSymbolIndex>()

		runBlocking(Dispatchers.IO) {
			listOf("c1:a", "c1:b")
				.map { identity -> async { runCatching { libraries.importInto(index, identity) } } }
				.awaitAll()
		}

		assertThat(most.get()).isEqualTo(1)
		assertThat(importTemp.listFiles().orEmpty()).isEmpty()
	}

	private fun TestService.refreshAndAwait(): JvmSymbolIndex {
		val registry = IndexRegistry()
		runBlocking {
			initialize(registry)
			refresh().join()
		}
		return registry.require(KEY)
	}

	private inner class TestService(
		libraries: PrebuiltLibraries?,
		tracker: IndexingProgressTracker = IndexingProgressTracker(),
		loadError: Throwable? = null,
	) : JarIndexingService(
			context,
			tracker,
			workspaceSupplier = { mockk<Workspace>() },
			prebuiltLibraries = { if (loadError != null) throw loadError else libraries },
		) {
		override val id = "jar-indexing-service-prebuilt-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = INDEX_NAME

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_prebuilt_test.db"
		const val BUILT_DB = "jar_indexing_service_prebuilt_built.db"
		const val INDEX_NAME = "jar-indexing-service-prebuilt-test-index"
		val KEY = IndexKey<JvmSymbolIndex>("jar-indexing-service-prebuilt-test")
	}
}
