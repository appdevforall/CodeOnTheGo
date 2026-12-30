package org.appdevforall.codeonthego.lsp.kotlin.completion

import android.database.sqlite.SQLiteDiskIOException
import com.google.common.truth.Truth.assertThat
import io.mockk.MockKMatcherScope
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.sentry.ScopeCallback
import io.sentry.Sentry
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.indexing.jvm.JvmClassInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmFunctionInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmSourceLanguage
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolKind
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/**
 * One failing source or symbol must cost only its own suggestions, not the whole completion result.
 *
 * Only the library JAR tests reach their failure the way a device does. The others make the symbol
 * index throw or return a malformed row.
 */
internal class CompletionFailureIsolationTest : KtLspTest() {
	override val enableParserEventSystem = true

	private lateinit var libraryJar: Path

	private val openedPaths = mutableListOf<Path>()

	override fun extraLibraryJars(baseDir: Path): List<Path> {
		libraryJar = writeLibraryJar(baseDir)
		return listOf(libraryJar)
	}

	@Before
	fun setUp() {
		CompletionFailures.reset()
		mockkStatic(Sentry::class)
	}

	@After
	fun tearDown() {
		unmockkStatic(Sentry::class)
		openedPaths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
		openedPaths.clear()
	}

	@Test
	fun `every source contributes when none fails`() {
		insertSymbol("DepUnimported", JvmClassInfo(internalName = "other/DepUnimported"))

		assertThat(completeInFunction("dep")).containsAtLeast("depLocal", "DepLibrary", "DepUnimported", "do")
		assertThat(completeInFunction("Holder().dep")).contains("depMember")
	}

	@Test
	fun `a library JAR deleted after it was listed keeps local and keyword suggestions`() {
		// Lists the JAR without reading DepLibrary, whose name does not match.
		assertThat(completeInFunction("depLocal")).contains("depLocal")

		Files.delete(libraryJar)

		assertThat(completeInFunction("dep")).containsAtLeast("depLocal", "do")
		// Expected during a build, as in SourceFileIndexer.
		verifyReports(0) { any() }
	}

	@Test
	fun `a failing symbol index keeps local and keyword suggestions`() {
		env.onSymbolIndexQuery = { throw SQLiteDiskIOException("disk I/O error") }

		assertThat(completeInFunction("dep")).containsAtLeast("depLocal", "DepLibrary", "do")
	}

	@Test
	fun `a failing extension lookup keeps member suggestions`() {
		env.onSymbolIndexQuery = { throw SQLiteDiskIOException("disk I/O error") }

		assertThat(completeInFunction("Holder().dep")).contains("depMember")
	}

	@Test
	fun `a symbol that cannot be converted keeps every other suggestion`() {
		insertSymbol("DepBefore", JvmClassInfo(internalName = "other/DepBefore"))
		// A class row without class data: building its item throws ClassCastException.
		insertSymbol("DepBroken", JvmFunctionInfo())
		insertSymbol("DepLater", JvmClassInfo(internalName = "other/DepLater"))

		val labels = completeInFunction("dep")

		assertThat(labels).containsAtLeast("depLocal", "DepBefore", "DepLater", "do")
		assertThat(labels).doesNotContain("DepBroken")
	}

	@Test
	fun `a lasting failure is reported once however often completion runs`() {
		env.onSymbolIndexQuery = { throw SQLiteDiskIOException("disk I/O error") }

		repeat(3) { completeInFunction("dep") }

		verifyReports(1) { ofType<SQLiteDiskIOException>() }
	}

	@Test
	fun `a different failure of the same source is reported too`() {
		env.onSymbolIndexQuery = { throw SQLiteDiskIOException("disk I/O error") }
		completeInFunction("dep")
		env.onSymbolIndexQuery = { throw IllegalStateException("bad row") }
		completeInFunction("dep")

		verifyReports(1) { ofType<SQLiteDiskIOException>() }
		verifyReports(1) { ofType<IllegalStateException>() }
	}

	@Test
	fun `a failure before any source runs is reported`() {
		completeInFunction("depLocal")
		// Not a missing file: the JAR is still there, but no longer the one that was listed.
		Files.write(libraryJar, ByteArray(10))

		assertThat(completeInFunction("DepLibrary().to")).isEmpty()
		verifyReports(1) { any() }
	}

	@Test
	fun `cancellation inside a source cancels the whole completion`() {
		env.onSymbolIndexQuery = { throw CancellationException("superseded") }
		val params = paramsInFunction("dep")

		assertThrows(CancellationException::class.java) { with(env) { doComplete(params) } }
		verifyReports(0) { any() }
	}

	@Test
	fun `a failure in a request that was cancelled counts as cancellation`() {
		val checker = ICancelChecker.Default()
		env.onSymbolIndexQuery = {
			checker.cancel()
			throw SQLiteDiskIOException("interrupted")
		}
		val params = paramsInFunction("dep", checker)

		assertThrows(CancellationException::class.java) { with(env) { doComplete(params) } }
		verifyReports(0) { any() }
	}

	private fun verifyReports(
		count: Int,
		error: MockKMatcherScope.() -> Throwable,
	) = verify(exactly = count) { Sentry.captureException(error(), any<ScopeCallback>()) }

	/** Labels offered with the caret right after [typed], inside a function body. */
	private fun completeInFunction(typed: String): List<String> {
		val params = paramsInFunction(typed)
		return with(env) { codeComplete(params) }.items.map { it.ideLabel }
	}

	private fun paramsInFunction(
		typed: String,
		cancelChecker: ICancelChecker = ICancelChecker.NOOP,
	): CompletionParams {
		val before =
			"""
			package p
			import lib.*
			class Holder { fun depMember() {} }
			fun depLocal() {}
			fun f() {
			""".trimIndent() + "\n\t$typed"
		val content = "$before\n}\n"
		// The same path each time, so that no earlier file declares depLocal too.
		val name = "Main.kt"
		openedPaths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
		openedPaths.clear()
		createSourceFile(name, content)
		val path = env.sourceRoots.first().resolve(name)
		FileManager.onDocumentOpen(DocumentOpenEvent(path, content, 1))
		openedPaths.add(path)
		return CompletionParams(Position(0, 0, before.length), path, cancelChecker).apply { prefix = typed }
	}

	private fun insertSymbol(
		shortName: String,
		data: JvmSymbolInfo,
	) = runBlocking {
		env.ktSymbolIndex.libraryIndex.insert(
			JvmSymbol(
				key = "other/$shortName",
				sourceId = libraryJar.toString(),
				name = "other/$shortName",
				shortName = shortName,
				packageName = "other",
				kind = JvmSymbolKind.CLASS,
				language = JvmSourceLanguage.JAVA,
				data = data,
			),
		)
	}

	/** A JAR holding the Java class `lib.DepLibrary`. */
	private fun writeLibraryJar(baseDir: Path): Path {
		val classes = Files.createDirectories(baseDir.resolve("lib-classes"))
		val source = classes.resolve("DepLibrary.java")
		Files.write(source, "package lib; public class DepLibrary {}".toByteArray())
		val exitCode = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString())
		check(exitCode == 0) { "javac failed: $exitCode" }

		val jar = baseDir.resolve("lib.jar")
		JarOutputStream(Files.newOutputStream(jar)).use { out ->
			out.putNextEntry(JarEntry("lib/DepLibrary.class"))
			out.write(Files.readAllBytes(classes.resolve("lib/DepLibrary.class")))
			out.closeEntry()
		}
		return jar
	}
}
