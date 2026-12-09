package org.appdevforall.codeonthego.indexing.jvm

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_COMPLETION
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor.KEY_NAME
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.time.Duration.Companion.minutes

/**
 * The completion queries return what the kind-list queries they replace return, in the same order
 * (ADFA-7439), and are served by the partial (completion, name) index.
 */
@RunWith(RobolectricTestRunner::class)
class CompletionCandidateQueryTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	private val opened = mutableListOf<SQLiteIndex<JvmSymbol>>()

	private fun backing(contentIdentity: Boolean = false): SQLiteIndex<JvmSymbol> =
		SQLiteIndex(
			JvmSymbolDescriptor,
			context,
			DB_NAME,
			JvmSymbolIndex.FORMAT_VERSION,
			contentIdentity = contentIdentity,
		).also { opened += it }

	@After
	fun tearDown() {
		opened.forEach { it.close() }
		context.deleteDatabase(DB_NAME)
	}

	private fun symbol(
		sourceId: String,
		key: String,
		shortName: String,
		kind: JvmSymbolKind,
		containingClass: String = "",
	) = JvmSymbol(
		key = key,
		sourceId = sourceId,
		name = key,
		shortName = shortName,
		packageName = "com.example",
		kind = kind,
		language = JvmSourceLanguage.KOTLIN,
		data =
			when (kind) {
				in JvmSymbolKind.CLASSIFIER_KINDS, JvmSymbolKind.FILE_FACADE -> {
					JvmClassInfo(internalName = key, containingClassName = containingClass)
				}

				JvmSymbolKind.FIELD -> {
					JvmFieldInfo(containingClassName = containingClass)
				}

				else -> {
					JvmFunctionInfo(containingClassName = containingClass)
				}
			},
	)

	/** About 60 symbols per source over every kind, nested and top-level. */
	private fun fixedSymbols(sourceId: String): List<JvmSymbol> {
		val names = listOf("Foo", "foo", "FooBar", "fooBaz", "Fob", "get", "getX", "Getter", "xyz", "fun")
		val kinds =
			listOf(
				JvmSymbolKind.CLASS,
				JvmSymbolKind.COMPANION_OBJECT,
				JvmSymbolKind.FUNCTION,
				JvmSymbolKind.PROPERTY,
				JvmSymbolKind.EXTENSION_FUNCTION,
				JvmSymbolKind.FIELD,
			)
		return buildList {
			for (name in names) {
				for (kind in kinds) {
					add(symbol(sourceId, "$sourceId.top.$kind.$name", name, kind))
					add(symbol(sourceId, "$sourceId.member.$kind.$name", name, kind, containingClass = "com/example/Outer"))
				}
			}
		}
	}

	private fun rowsOf(symbols: Sequence<JvmSymbol>) = symbols.map { it.sourceId to it.key }.toList()

	private fun indexOver(backing: SQLiteIndex<JvmSymbol>): JvmSymbolIndex = JvmSymbolIndex(backing, BackgroundIndexer(backing))

	/** Both sides of one comparison; each is the rows as (source, key) in the order returned. */
	private fun JvmSymbolIndex.prefixPair(
		prefix: String,
		candidate: CompletionCandidate,
		limit: Int,
	): Pair<List<Pair<String, String>>, List<Pair<String, String>>> {
		val flagged = rowsOf(findCompletionCandidatesByPrefix(prefix, candidate, limit))
		val listed =
			when (candidate) {
				CompletionCandidate.ANYWHERE -> {
					findByPrefix(prefix, limit, kinds = CompletionCandidate.ANYWHERE_KINDS)
				}

				CompletionCandidate.TOP_LEVEL -> {
					findByPrefix(prefix, limit, kinds = CompletionCandidate.TOP_LEVEL_KINDS, topLevelOnly = true)
				}
			}
		return flagged to rowsOf(listed)
	}

	private fun JvmSymbolIndex.namedPair(
		name: String,
		candidate: CompletionCandidate,
		limit: Int,
	): Pair<List<Pair<String, String>>, List<Pair<String, String>>> {
		val flagged = rowsOf(findCompletionCandidatesNamed(name, candidate, limit))
		val listed =
			when (candidate) {
				CompletionCandidate.ANYWHERE -> {
					findBySimpleName(name, limit, kinds = CompletionCandidate.ANYWHERE_KINDS)
				}

				CompletionCandidate.TOP_LEVEL -> {
					findBySimpleName(name, limit, kinds = CompletionCandidate.TOP_LEVEL_KINDS, topLevelOnly = true)
				}
			}
		return flagged to rowsOf(listed)
	}

	private suspend fun fixedIndex(): JvmSymbolIndex {
		val backing = backing()
		backing.insertAll((fixedSymbols(A) + fixedSymbols(B)).asSequence())
		return indexOver(backing).also { it.setActiveSources(setOf(A, B)) }
	}

	@Test
	fun `completion prefix queries match the kind-list queries`() =
		runTest {
			val index = fixedIndex()
			val nonEmpty = mutableSetOf<String>()

			for (prefix in listOf("f", "F", "fo", "foo", "Foo", "g", "get", "x")) {
				for (candidate in CompletionCandidate.entries) {
					val (flagged, listed) = index.prefixPair(prefix, candidate, 300)
					assertThat(flagged).containsExactlyElementsIn(listed).inOrder()
					if (flagged.isNotEmpty()) nonEmpty += "$candidate:$prefix"
				}
			}

			for (prefix in listOf("f", "Foo", "get")) {
				for (candidate in CompletionCandidate.entries) {
					assertThat(nonEmpty).contains("$candidate:$prefix")
				}
			}
		}

	@Test
	fun `completion exact queries match the kind-list queries`() =
		runTest {
			val index = fixedIndex()

			for (name in listOf("Foo", "foo", "get")) {
				for (candidate in CompletionCandidate.entries) {
					val (flagged, listed) = index.namedPair(name, candidate, 300)
					assertThat(flagged).containsExactlyElementsIn(listed).inOrder()
					assertThat(flagged).isNotEmpty()
				}
			}
		}

	@Test
	fun `a limit that cuts the result cuts both sides alike`() =
		runTest {
			val index = fixedIndex()

			for (candidate in CompletionCandidate.entries) {
				val (flagged, listed) = index.prefixPair("f", candidate, 3)
				assertThat(flagged).hasSize(3)
				assertThat(listed).hasSize(3)
				assertThat(flagged).containsExactlyElementsIn(listed).inOrder()
				val (namedFlagged, namedListed) = index.namedPair("foo", candidate, 3)
				assertThat(namedFlagged).hasSize(3)
				assertThat(namedListed).hasSize(3)
				assertThat(namedFlagged).containsExactlyElementsIn(namedListed).inOrder()
			}
		}

	@Test
	fun `completion queries match the kind-list queries over real JARs`() =
		runTest(timeout = 10.minutes) {
			val backing = backing()
			val jars = listOf(testClasspathJar(Unit::class.java), testClasspathJar(org.junit.Test::class.java))
			val ids = jars.indices.map { "/lib$it.jar" }
			jars.forEachIndexed { i, jar ->
				backing.insertSource(ids[i], "fp", CombinedJarScanner.scan(jar.toPath(), ids[i]))
			}
			val index = indexOver(backing).also { it.setActiveSources(ids.toSet()) }

			var reachedLimit = false
			for (prefix in listOf("a", "get", "to")) {
				for (candidate in CompletionCandidate.entries) {
					val (flagged, listed) = index.prefixPair(prefix, candidate, 300)
					assertThat(flagged).containsExactlyElementsIn(listed).inOrder()
					if (flagged.size == 300) reachedLimit = true
				}
			}
			assertThat(reachedLimit).isTrue()
		}

	@Test
	fun `completion queries use the candidate index`() =
		runTest {
			val backing = backing()
			backing.insertAll((fixedSymbols(A) + fixedSymbols(B)).asSequence())

			val sources = listOf(A, B)
			val prefixPlan =
				backing.explainQuery(
					indexQuery {
						eq(KEY_COMPLETION, CompletionCandidate.ANYWHERE.name)
						prefix(KEY_NAME, "fo")
						sourceIds = sources
						limit = 300
					},
				)
			val exactPlan =
				backing.explainQuery(
					indexQuery {
						eq(KEY_COMPLETION, CompletionCandidate.TOP_LEVEL.name)
						eq(KEY_NAME, "foo")
						sourceIds = sources
						limit = 300
					},
				)

			assertThat(prefixPlan).contains(CANDIDATE_INDEX)
			assertThat(exactPlan).contains(CANDIDATE_INDEX)
		}

	@Test
	fun `completion queries use the candidate index with content identity`() =
		runTest {
			val backing = backing(contentIdentity = true)
			backing.linkPaths(listOf(PathLink(A, "stat", "X"), PathLink(B, "stat", "Y")), now = 1L)
			backing.insertSource("X", "fp", fixedSymbols("X").asFlow())
			backing.insertSource("Y", "fp", fixedSymbols("Y").asFlow())

			val plan =
				backing.explainQuery(
					indexQuery {
						eq(KEY_COMPLETION, CompletionCandidate.ANYWHERE.name)
						prefix(KEY_NAME, "fo")
						sourceIds = listOf(A, B)
						limit = 300
					},
				)

			assertThat(plan).contains(CANDIDATE_INDEX)
		}

	/**
	 * A library index on a phone: about 60 sources in the IN list, statistics from `optimize()`, and
	 * mostly members and fields, so only about 15% of rows are candidates (ADFA-7439). The planner must
	 * still prefer the partial index to the `(_sid, _key)` primary key.
	 */
	@Test
	fun `completion queries use the candidate index for a realistic library after optimize`() =
		runTest {
			val backing = backing()
			val sources = (0 until 60).map { "/lib$it.jar" }
			for (source in sources) {
				backing.insertAll(librarySymbols(source).asSequence())
			}
			backing.optimize()
			// optimize() skips ANALYZE on SQLite older than 3.32, which would leave this test planning without statistics.
			assertThat(statisticsRows()).isGreaterThan(0)

			val prefixPlan =
				backing.explainQuery(
					indexQuery {
						eq(KEY_COMPLETION, CompletionCandidate.ANYWHERE.name)
						prefix(KEY_NAME, "na")
						sourceIds = sources
						limit = 300
					},
				)
			val exactPlan =
				backing.explainQuery(
					indexQuery {
						eq(KEY_COMPLETION, CompletionCandidate.TOP_LEVEL.name)
						eq(KEY_NAME, "name7")
						sourceIds = sources
						limit = 300
					},
				)

			assertThat(prefixPlan).contains(CANDIDATE_INDEX)
			assertThat(exactPlan).contains(CANDIDATE_INDEX)
		}

	/** Counts the symbols table's `sqlite_stat1` rows over a second connection; 0 without the table. */
	private fun statisticsRows(): Int =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
			val hasStatTable =
				db.rawQuery("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_stat1'", null).use { it.moveToFirst() }
			if (!hasStatTable) return@use 0
			db.rawQuery("SELECT COUNT(*) FROM sqlite_stat1 WHERE tbl = '$SYMBOLS_TABLE'", null).use {
				if (it.moveToFirst()) it.getInt(0) else 0
			}
		}

	/** 100 symbols: 10 classes, 5 top-level functions, 45 member functions and 40 fields. */
	private fun librarySymbols(sourceId: String): List<JvmSymbol> =
		buildList {
			for (i in 0 until 100) {
				val (kind, containing) =
					when {
						i < 10 -> JvmSymbolKind.CLASS to ""
						i < 15 -> JvmSymbolKind.FUNCTION to ""
						i < 60 -> JvmSymbolKind.FUNCTION to "com/example/Outer"
						else -> JvmSymbolKind.FIELD to "com/example/Outer"
					}
				add(symbol(sourceId, "$sourceId.$i", "name${i % 25}", kind, containing))
			}
		}

	private companion object {
		const val DB_NAME = "completion_candidate_test.db"
		const val A = "/a.jar"
		const val B = "/b.jar"
		const val CANDIDATE_INDEX = "idx_jvm_symbols_f_completion_f_name_lower"
		const val SYMBOLS_TABLE = "jvm_symbols"
	}
}
