package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.ContentAddressedSources
import org.appdevforall.codeonthego.indexing.api.Index
import org.appdevforall.codeonthego.indexing.jvm.JarContentIdentity.identityOf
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

	@Test
	fun `a prune during another pass's scan keeps that pass's source`() {
		val x = jar("x.jar", "p/Xx")
		val y = jar("y.jar", "p/Yy")
		val idY = identityOf(y)
		val gate = CompletableDeferred<Unit>()
		TestService(wrap = { SeamIndex(it, holdIdentity = idY, gate = gate) }).use { service ->
			val index = service.pass(x)

			// Pass B submits y, whose scan then waits on the gate.
			jars = setOf(x.absolutePath, y.absolutePath)
			val passB = service.refresh()
			runBlocking { withTimeout(10_000) { while (y.absolutePath !in index.paths()) delay(10) } }

			// Another pass drops y from the workspace and prunes while y is still being scanned.
			jars = setOf(x.absolutePath)
			runBlocking { service.refresh().join() }

			gate.complete(Unit)
			runBlocking { passB.join() }

			// y is out of the workspace now, but its finished source must still be there to show.
			assertThat(index.has(idY)).isTrue()
			assertThat(service.pass(x, y).findTopLevelClassesNamed("Yy", listOf(y.absolutePath)).count()).isEqualTo(1)
		}
	}

	@Test
	fun `a prune that fails partway finishes after the next pass`() {
		val a = jar("a.jar", "p/Aa")
		val b = jar("b.jar", "p/Bb")
		lateinit var seam: SeamIndex
		TestService(wrap = { SeamIndex(it, failFirstDrop = true).also { s -> seam = s } }).use { service ->
			service.pass(a, b)
			b.delete()
			service.pass(a)
			val interrupted = seam.detached.single()
			assertThat(seam.finished).doesNotContain(interrupted)

			service.pass(a)

			assertThat(seam.finished).contains(interrupted)
		}
	}

	private inner class TestService(
		workspace: Workspace? = mockk<Workspace>(),
		wrap: (SQLiteIndex<JvmSymbol>) -> Index<JvmSymbol> = { it },
	) : JarIndexingService(
			context,
			IndexingProgressTracker(),
			workspaceSupplier = { workspace },
			clock = { now },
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
				val wrapped = wrap(backing)
				JvmSymbolIndex(wrapped, BackgroundIndexer(wrapped))
			},
		) {
		override val id = "jar-indexing-service-prune-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = "jar-indexing-service-prune-test-index"

		val index: JvmSymbolIndex by lazy { IndexRegistry().also { runBlocking { initialize(it) } }.require(KEY) }

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	/**
	 * Delegates to the SQLite index, holding the scan of [holdIdentity] until [gate] completes and
	 * failing the first [dropDetachedChunk] when [failFirstDrop] is set; records each detached `_sid` and
	 * each one whose rows are gone.
	 */
	private class SeamIndex(
		private val backing: SQLiteIndex<JvmSymbol>,
		private val holdIdentity: String? = null,
		private val gate: CompletableDeferred<Unit> = CompletableDeferred(),
		private var failFirstDrop: Boolean = false,
	) : Index<JvmSymbol> by backing,
		ContentAddressedSources by backing {
		val detached = java.util.Collections.synchronizedSet(linkedSetOf<Long>())
		val finished = java.util.Collections.synchronizedSet(linkedSetOf<Long>())

		override suspend fun insertSource(
			sourceId: String,
			fingerprint: String,
			entries: Flow<JvmSymbol>,
		) {
			if (sourceId == holdIdentity) gate.await()
			backing.insertSource(sourceId, fingerprint, entries)
		}

		override suspend fun detachPrunable(
			protectPaths: Set<String>,
			cutoff: Long,
		): List<Long> = backing.detachPrunable(protectPaths, cutoff).also { detached += it }

		override suspend fun dropDetachedChunk(sid: Long): Boolean {
			if (failFirstDrop) {
				failFirstDrop = false
				error("drop failed")
			}
			return backing.dropDetachedChunk(sid).also { if (it) finished += sid }
		}
	}

	private companion object {
		const val DB_NAME = "jar_indexing_service_prune_test.db"
		const val DAY = 86_400_000L
		const val DAY0 = 1_700_000_000_000L
		const val MODIFIED_AT = 1_650_000_000_000L
		val KEY = IndexKey<JvmSymbolIndex>("jar-indexing-service-prune-test")
	}
}
