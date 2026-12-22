package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.service.IndexKey
import org.appdevforall.codeonthego.indexing.service.IndexRegistry
import org.appdevforall.codeonthego.indexing.service.IndexingProgressTracker
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** ADFA-7441: the index is built from the prebuilt libraries while CoGo installs its assets. */
@RunWith(RobolectricTestRunner::class)
class PrebuiltIndexBuilderTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val shipped: File get() = File(temp.root, "shipped")
	private val importTemp: File get() = File(temp.root, "import-temp")
	private val target: File get() = context.getDatabasePath(DB_NAME)
	private val building: File get() = context.getDatabasePath(DB_NAME + PrebuiltIndexBuilder.BUILDING_SUFFIX)

	/** The phone's JARs: library name to path. */
	private val jars = mutableMapOf<String, String>()

	/** The manifest line of each library shipped so far. */
	private val manifestLines = mutableListOf<String>()

	@After
	fun tearDown() {
		val building = DB_NAME + PrebuiltIndexBuilder.BUILDING_SUFFIX
		listOf(DB_NAME, building, building + PrebuiltIndexBuilder.BUILDING_SUFFIX, EXPORT_DB, PLAIN_DB).forEach(context::deleteDatabase)
	}

	/**
	 * Writes the phone's JAR [name] holding [phoneClass], and ships rows for its identity that hold
	 * [shippedClass] instead, as the build exports them, so a query tells imported rows from scanned ones.
	 */
	private fun ship(
		name: String,
		phoneClass: String,
		shippedClass: String,
	): String {
		val jar = writeClassesJar(File(temp.root, "phone/$name.jar"), phoneClass)
		val identity = JarContentIdentity.identityOf(jar)
		val source = writeClassesJar(File(temp.root, "built/$name.jar"), shippedClass)
		shipped.mkdirs()
		runBlocking {
			SQLiteIndex(
				JvmSymbolDescriptor,
				context,
				EXPORT_DB,
				JvmSymbolIndex.FORMAT_VERSION,
				writeSettings = IndexWriteSettings.BULK,
				contentIdentity = true,
			).use { built ->
				built.linkPaths(listOf(PathLink(source.path, "s", identity)), 0L)
				built.insertSource(identity, identity, CombinedJarScanner.scan(source.toPath(), identity))
				built.exportSource(identity, File(shipped, "$name.db"))
			}
		}
		context.deleteDatabase(EXPORT_DB)
		jars[name] = jar.absolutePath
		manifestLines += "$identity\t$name.db\t1"
		return identity
	}

	private fun manifest() =
		(listOf(PrebuiltLibraries.MANIFEST_HEADER, "format ${JvmSymbolIndex.FORMAT_VERSION}") + manifestLines).joinToString("\n")

	/** The shipped libraries; each file opened is added to [opened]. */
	private fun libraries(opened: MutableList<String> = mutableListOf()): PrebuiltLibraries =
		checkNotNull(
			PrebuiltLibraries.parse(
				manifest(),
				JvmSymbolIndex.FORMAT_VERSION,
				importTemp,
			) { file ->
				opened += file
				File(shipped, file).inputStream()
			},
		)

	private fun build(libraries: PrebuiltLibraries = libraries()) = runBlocking { PrebuiltIndexBuilder.build(context, libraries, DB_NAME) }

	private fun <R> read(
		db: File,
		sql: String,
		row: (android.database.Cursor) -> R,
	): List<R> =
		SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
			d.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(row(c)) } }
		}

	/** `identity -> (fingerprint, _pinned)` of every source in the built index. */
	private fun sources(): Map<String, Pair<String?, Int>> =
		read(target, "SELECT _source_id, _fingerprint, _pinned FROM jvm_symbols_sources") {
			it.getString(0) to (it.getString(1) to it.getInt(2))
		}.toMap()

	private fun indexSql(db: File): Set<String> =
		read(db, "SELECT sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL") { it.getString(0) }.toSet()

	/** Runs a pass of the library index over [jars] with [libraries] shipped, and returns each JAR's classes in `p`. */
	private fun pass(libraries: PrebuiltLibraries): Map<String, Set<String>> {
		val service = TestService(libraries, jars.values.toSet())
		try {
			val registry = IndexRegistry()
			runBlocking {
				service.initialize(registry)
				service.refresh().join()
			}
			val index = registry.require(KEY)
			return jars.mapValues { (_, path) ->
				index.findTopLevelClassesInPackage("p", listOf(path)).map { it.shortName }.toSet()
			}
		} finally {
			service.close()
		}
	}

	@Test
	fun `the build imports and pins every shipped library, so the first pass imports and scans none`() {
		val a = ship("a", "p/Aa", "p/Za")
		val b = ship("b", "p/Bb", "p/Zb")
		val libraries = libraries()

		assertThat(build(libraries)).isEqualTo(2)

		assertThat(building.exists()).isFalse()
		assertThat(sources()).containsExactly(a, a to libraries.bundle, b, b to libraries.bundle)
		val opened = mutableListOf<String>()
		assertThat(pass(libraries(opened))).containsExactly("a", setOf("Za"), "b", setOf("Zb"))
		assertThat(opened).isEmpty()
		assertThat(importTemp.listFiles().orEmpty()).isEmpty()
	}

	@Test
	fun `the built index has the indexes a new index creates`() {
		ship("a", "p/Aa", "p/Za")
		build()
		JvmSymbolIndex.createSqliteIndex(context, PLAIN_DB, JvmSymbolIndex.INDEX_NAME_LIBRARY, contentIdentity = true).close()

		assertThat(indexSql(target)).isNotEmpty()
		assertThat(indexSql(target)).isEqualTo(indexSql(context.getDatabasePath(PLAIN_DB)))
	}

	@Test
	fun `an index an earlier setup left is replaced`() {
		val old = ship("old", "p/Oo", "p/Zo")
		build()
		manifestLines.clear()
		jars.clear()
		val a = ship("a", "p/Aa", "p/Za")

		assertThat(build()).isEqualTo(1)

		assertThat(sources().keys).containsExactly(a)
		assertThat(sources().keys).doesNotContain(old)
	}

	@Test
	fun `a library that cannot be imported is left out, and scanned when a project needs it`() {
		val a = ship("a", "p/Aa", "p/Za")
		val b = ship("b", "p/Bb", "p/Zb")
		File(shipped, "b.db").writeText("not a database")
		val libraries = libraries()
		val failed = mutableListOf<String>()

		assertThat(runBlocking { PrebuiltIndexBuilder.build(context, libraries, DB_NAME) { library, _ -> failed += library.file } })
			.isEqualTo(1)

		assertThat(failed).containsExactly("b.db")
		assertThat(sources()[a]).isEqualTo(a to libraries.bundle)
		assertThat(sources()[b]?.first).isNull()
		assertThat(pass(libraries())).containsExactly("a", setOf("Za"), "b", setOf("Bb"))
	}

	@Test
	fun `a failure report that throws does not end the build`() {
		ship("a", "p/Aa", "p/Za")
		val b = ship("b", "p/Bb", "p/Zb")
		val c = ship("c", "p/Cc", "p/Zc")
		File(shipped, "b.db").writeText("not a database")

		val built = runBlocking { PrebuiltIndexBuilder.build(context, libraries(), DB_NAME) { _, _ -> error("report failed") } }

		assertThat(built).isEqualTo(2)
		assertThat(sources()[c]?.second).isNotEqualTo(0)
		assertThat(sources()[b]?.first).isNull()
	}

	@Test
	fun `files an old index left beside its name are deleted with it`() {
		ship("a", "p/Aa", "p/Za")
		val sidecars = listOf("-journal", "-wal", "-shm").map { File(target.path + it) }
		target.parentFile?.mkdirs()
		sidecars.forEach { it.writeText("left by an old index") }

		assertThat(build()).isEqualTo(1)

		sidecars.forEach { assertThat(it.exists()).isFalse() }
		assertThat(pass(libraries())).containsExactly("a", setOf("Za"))
	}

	@Test
	fun `a cancelled build leaves no index and no temporary file`() {
		ship("a", "p/Aa", "p/Za")
		val cancelling =
			checkNotNull(
				PrebuiltLibraries.parse(manifest(), JvmSymbolIndex.FORMAT_VERSION, importTemp) {
					throw kotlinx.coroutines.CancellationException("install cancelled")
				},
			)

		val thrown = runCatching { build(cancelling) }.exceptionOrNull()

		assertThat(thrown).isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
		assertThat(target.exists()).isFalse()
		assertThat(building.exists()).isFalse()
	}

	@Test
	fun `an index created while the build runs is kept`() {
		ship("a", "p/Aa", "p/Za")
		// Creates the index while the build imports, as a project opened meanwhile would.
		val racing =
			checkNotNull(
				PrebuiltLibraries.parse(
					manifest(),
					JvmSymbolIndex.FORMAT_VERSION,
					importTemp,
				) { file ->
					JvmSymbolIndex.createSqliteIndex(context, DB_NAME, JvmSymbolIndex.INDEX_NAME_LIBRARY, contentIdentity = true).close()
					File(shipped, file).inputStream()
				},
			)

		assertThat(build(racing)).isEqualTo(0)

		assertThat(target.exists()).isTrue()
		assertThat(sources()).isEmpty()
		assertThat(building.exists()).isFalse()
	}

	@Test
	fun `a build that imports nothing leaves no index`() {
		ship("a", "p/Aa", "p/Za")
		File(shipped, "a.db").writeText("not a database")

		assertThat(build()).isEqualTo(0)

		assertThat(target.exists()).isFalse()
		assertThat(building.exists()).isFalse()
	}

	@Test
	fun `a database a killed build left is not built on`() {
		val old = ship("old", "p/Oo", "p/Zo")
		// A valid database under the temporary name, as a build killed after importing "old" leaves it.
		runBlocking { PrebuiltIndexBuilder.build(context, libraries(), building.name) }
		assertThat(building.exists()).isTrue()
		manifestLines.clear()
		jars.clear()
		val a = ship("a", "p/Aa", "p/Za")

		assertThat(build()).isEqualTo(1)

		assertThat(building.exists()).isFalse()
		assertThat(sources().keys).containsExactly(a)
		assertThat(sources().keys).doesNotContain(old)
		assertThat(pass(libraries())).containsExactly("a", setOf("Za"))
	}

	private inner class TestService(
		libraries: PrebuiltLibraries,
		private val jars: Set<String>,
	) : JarIndexingService(
			context,
			IndexingProgressTracker(),
			workspaceSupplier = { mockk<Workspace>() },
			prebuiltLibraries = { libraries },
		) {
		override val id = "prebuilt-index-builder-test"
		override val indexKey = KEY
		override val dbName = DB_NAME
		override val indexName = JvmSymbolIndex.INDEX_NAME_LIBRARY

		override fun jarsToIndex(workspace: Workspace): Set<String> = jars
	}

	private companion object {
		const val DB_NAME = "prebuilt_index_builder_test.db"
		const val EXPORT_DB = "prebuilt_index_builder_export.db"
		const val PLAIN_DB = "prebuilt_index_builder_plain.db"
		val KEY = IndexKey<JvmSymbolIndex>("prebuilt-index-builder-test")
	}
}
