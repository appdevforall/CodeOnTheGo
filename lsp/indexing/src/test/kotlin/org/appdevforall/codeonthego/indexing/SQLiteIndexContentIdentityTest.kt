package org.appdevforall.codeonthego.indexing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.PathRecord
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SQLiteIndexContentIdentityTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	// One row per transaction, so a pass's rows are committed while it runs.
	private fun open() =
		SQLiteIndex(
			descriptor = packagedEntryDescriptor,
			context = context,
			dbName = DB_NAME,
			formatVersion = 1,
			writeSettings = IndexWriteSettings(batchSize = 1),
			contentIdentity = true,
		)

	private var index = open()

	@After
	fun tearDown() {
		index.close()
		context.deleteDatabase(DB_NAME)
	}

	private fun entries(
		identity: String,
		vararg keys: String,
	) = keys.asFlow().map { PackagedEntry(it, identity, "p.q") }

	private suspend fun link(
		path: String,
		stat: String,
		identity: String,
	) = index.linkPaths(listOf(PathLink(path, stat, identity)), NOW)

	private suspend fun indexed(
		path: String,
		stat: String,
		identity: String,
		vararg keys: String,
	) {
		link(path, stat, identity)
		index.insertSource(identity, identity, entries(identity, *keys))
	}

	@Test
	fun `two paths to one identity share one source`() =
		runTest {
			assertThat(index.linkPaths(listOf(PathLink("/a", "1:1", "X"), PathLink("/b", "2:2", "X")), NOW)).containsExactly("X")
			assertThat(index.pathRecords())
				.containsExactly("/a", PathRecord("1:1", "X", false, null, null), "/b", PathRecord("2:2", "X", false, null, null))

			index.insertSource("X", "X", entries("X", "k1"))

			assertThat(index.pathRecords().mapValues { it.value.indexed }).containsExactly("/a", true, "/b", true)
			assertThat(link("/c", "3:3", "X")).isEmpty()
		}

	@Test
	fun `a path keeps its complete source until the new identity's pass completes`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")
			assertThat(link("/a", "2:2", "Y")).containsExactly("Y")
			var midPass: PathRecord? = null

			index.insertSource(
				"Y",
				"Y",
				flow {
					emit(PackagedEntry("k2", "Y", "p.q"))
					midPass = index.pathRecords()["/a"]
				},
			)

			assertThat(midPass).isEqualTo(PathRecord("1:1", "X", true, "2:2", "Y"))
			assertThat(index.pathRecords()["/a"]).isEqualTo(PathRecord("2:2", "Y", true, null, null))
		}

	@Test
	fun `a path whose new identity is already indexed moves at once`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")
			indexed("/b", "1:1", "Y", "k2")

			assertThat(link("/a", "3:3", "Y")).isEmpty()
			assertThat(index.pathRecords()["/a"]).isEqualTo(PathRecord("3:3", "Y", true, null, null))
		}

	@Test
	fun `a path showing an incomplete source moves at once`() =
		runTest {
			link("/a", "1:1", "X")
			link("/a", "2:2", "Y")

			assertThat(index.pathRecords()["/a"]).isEqualTo(PathRecord("2:2", "Y", false, null, null))
		}

	@Test
	fun `an identity is never taken for a path`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")

			assertThat(index.containsSource("/a")).isTrue()
			assertThat(index.containsSource("X")).isFalse()
		}

	@Test
	fun `unlinked paths are forgotten and the rest survive reopening`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")
			link("/b", "1:1", "X")
			index.unlinkPaths(listOf("/b"))
			index.close()
			index = open()

			assertThat(index.pathRecords()).containsExactly("/a", PathRecord("1:1", "X", true, null, null))
			assertThat(index.containsSource("/a")).isTrue()
			assertThat(index.containsSource("/b")).isFalse()
		}

	private fun query(vararg paths: String) = index.query(IndexQuery(sourceIds = paths.toList(), limit = 0)).toList()

	@Test
	fun `each path reports the shared rows under its own path`() =
		runTest {
			index.linkPaths(listOf(PathLink("/b", "1:1", "X"), PathLink("/a", "1:1", "X")), NOW)
			index.insertSource("X", "X", entries("X", "k1", "k2"))

			assertThat(query("/b").map { it.sourceId }).containsExactly("/b", "/b")
			assertThat(query("/a", "/b").map { it.key to it.sourceId })
				.containsExactly("k1" to "/a", "k2" to "/a", "k1" to "/b", "k2" to "/b")
			assertThat(index.containsPackage("p.q", listOf("/b"))).isTrue()
			assertThat(index.containsPackage("p.q", listOf("/none"))).isFalse()
		}

	@Test
	fun `an unscoped read reports shared rows under every linked path`() =
		runTest {
			index.linkPaths(listOf(PathLink("/a", "1:1", "X"), PathLink("/b", "1:1", "X")), NOW)
			index.insertSource("X", "X", entries("X", "k1", "k2"))

			assertThat(index.query(IndexQuery(limit = 0)).map { it.key to it.sourceId }.toList())
				.containsExactly("k1" to "/a", "k2" to "/a", "k1" to "/b", "k2" to "/b")
		}

	@Test
	fun `a limited read over shared paths stops at the limit`() =
		runTest {
			index.linkPaths(listOf(PathLink("/a", "1:1", "X"), PathLink("/b", "1:1", "X")), NOW)
			index.insertSource("X", "X", entries("X", "k1", "k2"))

			// Two keys reached through two paths are four copies; the limit counts copies.
			assertThat(index.query(IndexQuery(sourceIds = listOf("/a", "/b"), limit = 3)).toList()).hasSize(3)
		}

	@Test
	fun `a source no path reaches is invisible`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")
			index.insertSource("Z", "Z", flowOf(PackagedEntry("kz", "Z", "z.r")))

			assertThat(index.containsPackage("z.r", null)).isFalse()
			assertThat(index.query(IndexQuery(limit = 0)).map { it.key to it.sourceId }.toList()).containsExactly("k1" to "/a")
			assertThat(index.get("kz")).isNull()
			assertThat(index.get("k1")?.sourceId).isEqualTo("/a")
		}

	@Test
	fun `a query through a waiting path shows the old rows until the new pass completes`() =
		runTest {
			indexed("/a", "1:1", "X", "k1")
			link("/a", "2:2", "Y")
			var midPass: List<String>? = null

			index.insertSource(
				"Y",
				"Y",
				flow {
					emit(PackagedEntry("k2", "Y", "p.q"))
					midPass = query("/a").map { it.key }
				},
			)

			assertThat(midPass).containsExactly("k1")
			assertThat(query("/a").map { it.key }).containsExactly("k2")
		}

	private companion object {
		const val DB_NAME = "sqlite_index_content_identity_test.db"
		const val NOW = 1_700_000_000_000L
	}
}
