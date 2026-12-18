package org.appdevforall.codeonthego.indexing

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SQLiteIndexPruneTest {
	private val index =
		SQLiteIndex(
			descriptor = packagedEntryDescriptor,
			context = ApplicationProvider.getApplicationContext(),
			dbName = null,
			formatVersion = 1,
			writeSettings = IndexWriteSettings(batchSize = 1),
			contentIdentity = true,
		).apply { pruneChunkSize = 2 }

	@After
	fun tearDown() = index.close()

	private suspend fun link(
		path: String,
		identity: String,
		now: Long = NOW,
	) = index.linkPaths(listOf(PathLink(path, "1:1", identity)), now)

	private suspend fun indexed(
		path: String,
		identity: String,
		vararg keys: String,
		now: Long = NOW,
	) {
		link(path, identity, now)
		index.insertSource(identity, identity, keys.asFlow().map { PackagedEntry(it, identity, "p") })
	}

	private fun keysVia(path: String) = index.query(IndexQuery(sourceIds = listOf(path), limit = 0)).map { it.key }.toList()

	private suspend fun dropAll(sids: List<Long>) = sids.forEach { sid -> while (!index.dropDetachedChunk(sid)) Unit }

	@Test
	fun `an indexed source no path reaches is dropped chunk by chunk while queries answer`() =
		runTest {
			indexed("/a", "X", "k1", "k2", "k3", "k4", "k5")
			indexed("/b", "Y", "k6")
			index.unlinkPaths(listOf("/a"))

			val sid = index.detachPrunable(setOf("/b"), cutoff = 0).single()
			assertThat(index.dropDetachedChunk(sid)).isFalse()
			assertThat(keysVia("/b")).containsExactly("k6")
			dropAll(listOf(sid))

			assertThat(index.sourceFingerprint("X")).isNull()
			assertThat(index.detachPrunable(setOf("/b"), cutoff = 0)).isEmpty()
		}

	@Test
	fun `a chunk is deleted by rowid, not by reading all of the source's rows`() {
		// Without statistics, as on API 30 and below: nothing has optimized this index.
		val delete = index.explainPruneSymbols().lines().first()

		assertThat(delete).contains("INTEGER PRIMARY KEY (rowid=?)")
	}

	@Test
	fun `a source unused since the cutoff is pruned with its paths unless a protected path reaches it`() =
		runTest {
			indexed("/old", "X", "k1", now = 1_000)
			indexed("/kept", "Y", "k2", now = 1_000)
			indexed("/new", "Z", "k3", now = 5_000)

			dropAll(index.detachPrunable(setOf("/kept"), cutoff = 2_000))

			assertThat(index.pathRecords().keys).containsExactly("/kept", "/new")
			assertThat(index.sourceFingerprint("X")).isNull()
			assertThat(keysVia("/kept")).containsExactly("k2")
			assertThat(keysVia("/new")).containsExactly("k3")
			assertThat(index.containsSource("/old")).isFalse()
		}

	@Test
	fun `a recent unindexed source and a pending target are kept`() =
		runTest {
			link("/n", "N")
			index.unlinkPaths(listOf("/n"))
			indexed("/a", "X", "k1")
			index.linkPaths(listOf(PathLink("/a", "2:2", "Y")), NOW)

			assertThat(index.detachPrunable(emptySet(), cutoff = NOW - 1)).isEmpty()
			assertThat(index.pathRecords()["/a"]?.pendingIdentity).isEqualTo("Y")
		}

	@Test
	fun `an identity linked again mid-prune is indexed afresh and complete`() =
		runTest {
			indexed("/a", "X", "k1", "k2", "k3", "k4", "k5")
			index.unlinkPaths(listOf("/a"))
			val sid = index.detachPrunable(emptySet(), cutoff = 0).single()
			index.dropDetachedChunk(sid)

			assertThat(link("/b", "X")).containsExactly("X")
			index.insertSource("X", "X", flowOf(PackagedEntry("k1", "X", "p"), PackagedEntry("k9", "X", "p")))
			dropAll(listOf(sid))

			assertThat(keysVia("/b")).containsExactly("k1", "k9")
			assertThat(index.pathRecords()["/b"]?.indexed).isTrue()
		}

	@Test
	fun `a source pinned by a bundle survives both prune rules`() =
		runTest {
			indexed("/p", "P", "k1", now = 1_000)
			index.setPinned("P", 1)
			index.unlinkPaths(listOf("/p"))

			assertThat(index.detachPrunable(emptySet(), cutoff = 2_000)).isEmpty()
			assertThat(index.sourceFingerprint("P")).isEqualTo("P")

			index.setPinned("P", 0)
			assertThat(index.detachPrunable(emptySet(), cutoff = 2_000)).hasSize(1)
		}

	@Test
	fun `pins an earlier bundle set are moved to the shipped bundle or released`() =
		runTest {
			indexed("/kept", "KEPT", "k1", now = 1_000)
			indexed("/dropped", "DROPPED", "k2", now = 1_000)
			indexed("/current", "CURRENT", "k3", now = 1_000)
			index.setPinned("KEPT", 1)
			index.setPinned("DROPPED", 1)
			index.setPinned("CURRENT", 2)
			index.unlinkPaths(listOf("/kept", "/dropped", "/current"))

			assertThat(index.updatePins(2, setOf("KEPT", "CURRENT"))).isEqualTo(1)

			val pruned = index.detachPrunable(emptySet(), cutoff = 2_000)
			assertThat(pruned).hasSize(1)
			assertThat(index.sourceFingerprint("KEPT")).isEqualTo("KEPT")
			assertThat(index.sourceFingerprint("CURRENT")).isEqualTo("CURRENT")
			assertThat(index.updatePins(2, setOf("KEPT", "CURRENT"))).isEqualTo(0)
		}

	@Test
	fun `a pass whose source was detached fails instead of writing`() =
		runBlocking<Unit> {
			link("/a", "X", now = 1_000)
			val started = CompletableDeferred<Unit>()
			val detached = CompletableDeferred<Unit>()
			val pass =
				async(Dispatchers.Default) {
					runCatching {
						index.insertSource(
							"X",
							"X",
							flow {
								emit(PackagedEntry("k1", "X", "p"))
								started.complete(Unit)
								detached.await()
								emit(PackagedEntry("k2", "X", "p"))
							},
						)
					}
				}
			started.await()
			index.unlinkPaths(listOf("/a"))
			val sids = index.detachPrunable(emptySet(), cutoff = 2_000)
			detached.complete(Unit)

			assertThat(pass.await().exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
			dropAll(sids)
			assertThat(link("/b", "X")).containsExactly("X")
		}

	private companion object {
		const val NOW = 1_700_000_000_000L
	}
}
