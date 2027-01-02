package org.appdevforall.codeonthego.lsp.kotlin.completion

import android.database.sqlite.SQLiteDiskIOException
import com.google.common.truth.Truth.assertThat
import io.mockk.MockKMatcherScope
import io.mockk.every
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
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.lsp.kotlin.utils.renderName
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.appdevforall.codeonthego.projects.FileManager
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.symbols.receiverType
import org.jetbrains.kotlin.analysis.api.types.KaClassType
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
 * index throw or return a malformed row, or make reading one declaration's type throw.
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
		unmockkStatic(TYPE_RENDERING, CALLABLE_SYMBOLS)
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
		var lookedUp = false
		env.onSymbolIndexQuery = {
			lookedUp = true
			throw SQLiteDiskIOException("disk I/O error")
		}

		assertThat(completeInFunction("Holder().dep")).contains("depMember")
		assertThat(lookedUp).isTrue()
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

	@Test
	fun `running out of memory ends the request with no items`() {
		env.onSymbolIndexQuery = { throw OutOfMemoryError("test") }

		assertThat(completeInFunction("dep")).isEmpty()
	}

	@Test
	fun `running out of memory is not isolated, other errors are`() {
		assertThrows(OutOfMemoryError::class.java) { isolateFailure("test") { throw OutOfMemoryError("test") } }
		val result: String? = isolateFailure("test") { throw StackOverflowError("test") }
		assertThat(result).isNull()
	}

	@Test
	fun `a repeated failure is logged without its stack trace`() {
		val logged = mutableListOf<Pair<String, Throwable?>>()
		val sink = IdeLogRouter.ExternalSink { _, _, message, error -> logged += message to error }
		val failure = IllegalStateException("bad row")
		IdeLogRouter.addSink(sink)
		try {
			repeat(2) { CompletionFailures.record("repeated source", failure) }
		} finally {
			IdeLogRouter.removeSink(sink)
		}

		val (first, second) = logged.filter { "repeated source" in it.first }
		assertThat(first.second).isSameInstanceAs(failure)
		assertThat(second.second).isNull()
		assertThat(second.first).contains("IllegalStateException")
	}

	@Test
	fun `stack overflows that end in different frames are reported once`() {
		listOf("first", "second").forEach { method ->
			val overflow = StackOverflowError()
			overflow.stackTrace = arrayOf(StackTraceElement("Resolver", method, "Resolver.kt", 1))
			CompletionFailures.record("overflowing source", RuntimeException(overflow))
		}

		verifyReports(1) { ofType<RuntimeException>() }
	}

	@Test
	fun `a scope extension whose receiver cannot be read keeps the other callables`() {
		failReceiverTypeOf("depBroken")

		val labels =
			completeInFunction(
				"dep",
				function = "fun Holder.f()",
				declarations = "fun Holder.depFirst() {}\nfun Holder.depBroken() {}\nfun Holder.depLast() {}",
			)

		assertThat(labels).containsAtLeast("depLocal", "depFirst", "depLast", "depMember")
		assertThat(labels).doesNotContain("depBroken")
	}

	@Test
	fun `an extension whose receiver cannot be read keeps the other extensions of a value`() {
		failReceiverTypeOf("depBroken")

		val labels =
			completeInFunction(
				"Holder().dep",
				body = "fun Holder.depFirst() {}\n\tfun Holder.depBroken() {}\n\tfun Holder.depLast() {}",
			)

		assertThat(labels).containsAtLeast("depMember", "depFirst", "depLast")
		assertThat(labels).doesNotContain("depBroken")
	}

	@Test
	fun `a member that cannot be converted keeps the other members`() {
		failRenderingOfBroken()

		val labels =
			completeInFunction(
				"Many().dep",
				declarations = "class Broken\nclass Many { fun depFirst() {}\nfun depBroken(): Broken = Broken()\nfun depLast() {} }",
			)

		assertThat(labels).containsAtLeast("depFirst", "depLast")
		assertThat(labels).doesNotContain("depBroken")
	}

	@Test
	fun `a callable that cannot be converted keeps the other callables`() {
		failRenderingOfBroken()

		val labels =
			completeInFunction(
				"dep",
				declarations = "class Broken\nfun depFirst() {}\nfun depBroken(): Broken = Broken()\nfun depLast() {}",
			)

		assertThat(labels).containsAtLeast("depFirst", "depLast", "depLocal")
		assertThat(labels).doesNotContain("depBroken")
	}

	@Test
	fun `a classifier that cannot be converted keeps the other classifiers`() {
		failRenderingOfBroken()

		val labels =
			completeInFunction(
				"dep",
				declarations = "class Broken\nclass DepFirst\ntypealias DepBroken = Broken\nclass DepLast",
			)

		assertThat(labels).containsAtLeast("DepFirst", "DepLast", "DepLibrary")
		assertThat(labels).doesNotContain("DepBroken")
	}

	/** Makes reading the extension receiver of the callable named [name] throw. */
	private fun failReceiverTypeOf(name: String) {
		mockkStatic(CALLABLE_SYMBOLS)
		every { match<KaCallableSymbol> { it.name?.asString() == name }.receiverType } throws
			IllegalStateException("cannot read the receiver")
	}

	/** Makes rendering the type `Broken` throw, which a completion item does for a return type or an alias. */
	@OptIn(KaExperimentalApi::class)
	private fun failRenderingOfBroken() {
		mockkStatic(TYPE_RENDERING)
		every {
			any<KaSession>().renderName(match { (it as? KaClassType)?.classId?.shortClassName?.asString() == "Broken" }, any(), any())
		} throws IllegalStateException("cannot render the type")
	}

	private fun verifyReports(
		count: Int,
		error: MockKMatcherScope.() -> Throwable,
	) = verify(exactly = count) { Sentry.captureException(error(), any<ScopeCallback>()) }

	/** Labels offered with the caret right after [typed], inside a function body. */
	private fun completeInFunction(
		typed: String,
		function: String = "fun f()",
		declarations: String = "",
		body: String = "",
	): List<String> {
		val params = paramsInFunction(typed, function = function, declarations = declarations, body = body)
		return with(env) { codeComplete(params) }.items.map { it.ideLabel }
	}

	private fun paramsInFunction(
		typed: String,
		cancelChecker: ICancelChecker = ICancelChecker.NOOP,
		function: String = "fun f()",
		declarations: String = "",
		body: String = "",
	): CompletionParams {
		val before =
			"""
			package p
			import lib.*
			class Holder { fun depMember() {} }
			fun depLocal() {}
			""".trimIndent() + "\n$declarations\n$function {\n\t$body\n\t$typed"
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

	private companion object {
		const val TYPE_RENDERING = "org.appdevforall.codeonthego.lsp.kotlin.utils.TypeRenderingKt"
		const val CALLABLE_SYMBOLS = "org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbolKt"
	}
}
