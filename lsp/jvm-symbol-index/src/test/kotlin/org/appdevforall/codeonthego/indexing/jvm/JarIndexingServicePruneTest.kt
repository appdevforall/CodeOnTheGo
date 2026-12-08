package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.projects.api.Workspace
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.jvm.JarContentIdentity.identityOf
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** What a pass prunes, against a fake clock. */
@RunWith(RobolectricTestRunner::class)
class JarIndexingServicePruneTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()

	@Volatile
	private var now = DAY0

	@Volatile
	private var jars = emptySet<String>()

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	private fun jar(
		name: String,
		internalName: String,
	) = writeClassesJar(File(temp.root, name), internalName)

	/** Runs one pass over [files] at [now] and waits for it, prune included. */
	private fun TestService.pass(vararg files: File): JvmSymbolIndex =
		index.also {
			jars = files.map { f -> f.absolutePath }.toSet()
			runBlocking { refresh().join() }
		}

	private fun JvmSymbolIndex.has(identity: String) = runBlocking { sourceFingerprint(identity) } == identity

	private fun JvmSymbolIndex.paths() = runBlocking { contentSources!!.pathRecords().keys }

	@Test
	fun `the source of a deleted JAR is pruned`() {
		val a = jar("a.jar", "p/Aa")
		val b = jar("b.jar", "p/Bb")
		val idB = identityOf(b)
		TestService().use { service ->
			service.pass(a, b)
			b.delete()
			val index = service.pass(a)

			assertThat(index.has(idB)).isFalse()
			assertThat(index.has(identityOf(a))).isTrue()
			assertThat(index.paths()).containsExactly(a.absolutePath)
		}
	}

	@Test
	fun `a source unused for 30 days is pruned and indexed again when it returns`() {
		val a = jar("a.jar", "p/Aa")
		val b = jar("b.jar", "p/Bb")
		TestService().use { service ->
			service.pass(a, b)
			now = DAY0 + 29 * DAY
			assertThat(service.pass(a).has(identityOf(b))).isTrue()

			now = DAY0 + 31 * DAY
			val index = service.pass(a)
			assertThat(index.has(identityOf(b))).isFalse()
			assertThat(index.paths()).containsExactly(a.absolutePath)

			assertThat(service.pass(a, b).has(identityOf(b))).isTrue()
		}
	}

	@Test
	fun `the old source of a rewritten JAR is pruned once the new one is indexed`() {
		val r = jar("R.jar", "p/Aa").apply { setLastModified(MODIFIED_AT) }
		val old = identityOf(r)
		TestService().use { service ->
			service.pass(r)
			writeClassesJar(r, "p/Bb").setLastModified(MODIFIED_AT + 60_000)
			val index = service.pass(r)

			assertThat(index.has(old)).isFalse()
			assertThat(index.has(identityOf(r))).isTrue()
			assertThat(index.findTopLevelClassesNamed("Bb", listOf(r.absolutePath)).count()).isEqualTo(1)
		}
	}

	@Test
	fun `a pass that finds no workspace prunes nothing`() {
		val a = jar("a.jar", "p/Aa")
		TestService().use { it.pass(a) }
		now = DAY0 + 31 * DAY

		TestService(workspace = null).use { service ->
			assertThat(service.pass().has(identityOf(a))).isTrue()
		}
	}

	private inner class TestService(
		workspace: Workspace? = mockk<Workspace>(),
	) : JarIndexingService(context, IndexingProgressTracker(), workspaceSupplier = { workspace }, clock = { now }) {
		override val id = "jar-indexing-service-prune-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = "jar-indexing-service-prune-test-index"

		val index: JvmSymbolIndex by lazy { IndexRegistry().also { runBlocking { initialize(it) } }.require(KEY) }

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_prune_test.db"
		const val DAY = 86_400_000L
		const val DAY0 = 1_700_000_000_000L
		const val MODIFIED_AT = 1_650_000_000_000L
		val KEY = IndexKey<JvmSymbolIndex>("jar-indexing-service-prune-test")
	}
}
