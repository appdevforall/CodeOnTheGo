package org.appdevforall.codeonthego.lsp.kotlin.compiler.services

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.jvm.JvmClassInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmSourceLanguage
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolKind
import org.appdevforall.codeonthego.indexing.jvm.JvmVisibility
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.KtSymbolIndex
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.KtModule
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.com.intellij.mock.MockProject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.nio.file.Path
import java.nio.file.Paths

/**
 * A library two modules share is indexed once, so a symbol found through either path carries the same
 * source id; [ProjectStructureProvider.findModuleForSourceId] must still give the module of the path
 * the symbol was found through.
 */
@RunWith(RobolectricTestRunner::class)
class SharedLibraryModuleLookupTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@OptIn(KaExperimentalApi::class)
	private fun module(
		name: String,
		roots: Set<Path>,
		deps: List<KtModule> = emptyList(),
	): KtModule =
		mockk(name = name) {
			every { contentRoots } returns roots
			every { directRegularDependencies } returns deps
			every { moduleDescription } returns "module '$name'"
		}

	private fun symbol() =
		JvmSymbol(
			key = "com/example/Foo",
			sourceId = IDENTITY,
			name = "com/example/Foo",
			shortName = "Foo",
			packageName = "com.example",
			kind = JvmSymbolKind.CLASS,
			language = JvmSourceLanguage.KOTLIN,
			visibility = JvmVisibility.PUBLIC,
			data = JvmClassInfo(),
		)

	@Test
	fun `a symbol from a shared library resolves to the module of the path it was found through`() =
		runBlocking<Unit> {
			val index = JvmSymbolIndex.createSqliteIndex(context, DB_NAME, "t", contentIdentity = true)
			try {
				index.contentSources!!.linkPaths(listOf(PathLink(JAR_1, "1:1", IDENTITY), PathLink(JAR_2, "1:1", IDENTITY)), 0L)
				index.indexSource(IDENTITY, fingerprint = IDENTITY) { flowOf(symbol()) }.join()
				index.setActiveSources(setOf(JAR_1, JAR_2))

				val lib1 = module("lib1", setOf(Paths.get(JAR_1)))
				val lib2 = module("lib2", setOf(Paths.get(JAR_2)))
				val provider = ProjectStructureProvider()
				provider.setupWith(
					project = mockk<MockProject>(relaxed = true),
					index = mockk<KtSymbolIndex>(relaxed = true),
					modules = listOf(module("app", setOf(Paths.get("/project/app/src/main/java")), deps = listOf(lib1, lib2))),
					libraryRoots = emptyList(),
				)

				val through1 = index.findTopLevelClassesNamed("Foo", listOf(JAR_1)).single()
				val through2 = index.findTopLevelClassesNamed("Foo", listOf(JAR_2)).single()

				assertThat(provider.findModuleForSourceId(through1.sourceId)).isSameInstanceAs(lib1)
				assertThat(provider.findModuleForSourceId(through2.sourceId)).isSameInstanceAs(lib2)
			} finally {
				index.close()
			}
		}

	@Test
	fun `a query over both copies finds the second module's library`() =
		runBlocking<Unit> {
			val index = JvmSymbolIndex.createSqliteIndex(context, DB_NAME, "t", contentIdentity = true)
			try {
				index.contentSources!!.linkPaths(listOf(PathLink(JAR_1, "1:1", IDENTITY), PathLink(JAR_2, "1:1", IDENTITY)), 0L)
				index.indexSource(IDENTITY, fingerprint = IDENTITY) { flowOf(symbol()) }.join()
				index.setActiveSources(setOf(JAR_1, JAR_2))

				val lib1 = module("lib1", setOf(Paths.get(JAR_1)))
				val lib2 = module("lib2", setOf(Paths.get(JAR_2)))
				val provider = ProjectStructureProvider()
				provider.setupWith(
					project = mockk<MockProject>(relaxed = true),
					index = mockk<KtSymbolIndex>(relaxed = true),
					modules = listOf(module("app", setOf(Paths.get("/project/app/src/main/java")), deps = listOf(lib1, lib2))),
					libraryRoots = emptyList(),
				)

				val found = index.findTopLevelClassesNamed("Foo", listOf(JAR_1, JAR_2)).toList()
				val second = found.single { it.sourceId == JAR_2 }

				assertThat(provider.findModuleForSourceId(second.sourceId)).isSameInstanceAs(lib2)
			} finally {
				index.close()
			}
		}

	private companion object {
		const val DB_NAME = "shared_library_module_lookup_test.db"
		const val IDENTITY = "c1:x"
		const val JAR_1 = "/libs/one/lib.jar"
		const val JAR_2 = "/libs/two/lib.jar"
	}
}
