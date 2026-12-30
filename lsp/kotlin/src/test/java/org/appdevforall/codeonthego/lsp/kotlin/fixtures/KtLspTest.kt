package org.appdevforall.codeonthego.lsp.kotlin.fixtures

import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.toMetadata
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPreemptedException
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPriority
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.ScheduledCancelChecker
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.UnpinnedAnalysis
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.analyzeMaybeDangling
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtFile
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Path

/**
 * Base class for plain JVM unit tests that need a real Kotlin Analysis API environment.
 *
 * Each test method gets a fresh [KtLspTestEnvironment] (see [KtLspTestRule]) backed by a
 * temporary source directory.
 */
@RunWith(RobolectricTestRunner::class)
abstract class KtLspTest {
	/** Source modules for this test class. Override to exercise inter-module resolution. */
	internal open val moduleSpecs: List<TestSourceModuleSpec> =
		listOf(TestSourceModuleSpec("src"))

	/**
	 * See [KtLspTestEnvironment]'s parameter of the same name. Override to `true` only for tests that
	 * open a document and drive resolution/ranges through the live KtFile it produces - the default
	 * `false` makes such files non-physical, which production never hits.
	 */
	internal open val enableParserEventSystem: Boolean = false

	/**
	 * The project layout to build the modules from, in place of [moduleSpecs]: write the sources under
	 * [baseDir], install a workspace and return its layout. Null keeps [moduleSpecs].
	 */
	internal open fun layout(baseDir: Path): KotlinModuleLayout? = null

	/** JARs to add as library modules: write them under [baseDir] and return their paths. */
	internal open fun extraLibraryJars(baseDir: Path): List<Path> = emptyList()

	@get:Rule
	@PublishedApi
	internal val lspTestRule = KtLspTestRule({ moduleSpecs }, { enableParserEventSystem }, ::layout, ::extraLibraryJars)

	internal val env: KtLspTestEnvironment
		get() = lspTestRule.env

	protected fun createSourceFile(
		relativePath: String,
		content: String,
	): KtFile = createSourceFile(moduleSpecs.first().name, relativePath, content)

	protected fun createSourceFile(
		moduleName: String,
		relativePath: String,
		content: String,
	): KtFile {
		val file = env.createSourceFile(moduleName, relativePath, content)
		// See the comment in `analyzeMaybeDanglingForTest` below: freshly-created files are invisible to
		// unqualified name resolution until they're registered with the symbol index's file metadata,
		// which in production happens via the background indexer. Do that synchronously here so every
		// file returned by this helper is resolvable.
		runBlocking { env.ktSymbolIndex.fileIndex.upsert(file.toMetadata(env.project, isIndexed = false)) }
		return file
	}

	protected fun <R> analyze(
		file: KtFile,
		action: KaSession.() -> R,
	): R = env.analyze(file, action)

	/**
	 * Runs [action] in a dangling-aware analysis session for [ktFile], the way an interactive request
	 * (completion, code action) does. Tests have no upstream cancellation source, hence [ICancelChecker.NOOP].
	 */
	@OptIn(UnpinnedAnalysis::class)
	internal fun <R> analyzeMaybeDanglingForTest(
		ktFile: KtFile,
		action: KaSession.() -> R,
	): R =
		env.project.read {
			analyzeMaybeDangling(ktFile, AnalysisPriority.INTERACTIVE, noopCancelChecker(), action)
		}

	/** A fresh scheduler-aware checker with no upstream cancellation source, for call sites that require one. */
	internal fun noopCancelChecker(): ScheduledCancelChecker = ScheduledCancelChecker(ICancelChecker.NOOP)

	/**
	 * A checker whose first checkpoint reports a preemption and every later one passes, as when another
	 * path's edit raises the analysis barrier once while a request runs.
	 */
	internal fun preemptedOnceCancelChecker(): ICancelChecker =
		object : ICancelChecker {
			private var preempted = false

			override fun cancel() {}

			override fun isCancelled(): Boolean = false

			override fun abortIfCancelled() {
				if (!preempted) {
					preempted = true
					throw AnalysisPreemptedException()
				}
			}
		}

	/** Resolves [call] to a function call and runs [action] inside the analyze block. */
	protected fun <R> analyzeMaybeDanglingForTest(
		call: KtCallElement,
		action: KaSession.(KaFunctionCall<*>?) -> R,
	): R {
		// `createSourceFile` writes the file and refreshes the VFS/module search scope, but unqualified
		// name resolution (e.g. resolving a call's callee) goes through `KtSymbolIndex.fileIndex`
		// (`DeclarationProvider.ktFilesForPackage`), which only learns about a file once it has been
		// scanned. In the real IDE that happens via the background indexer
		// (`KtSymbolIndex.syncIndexInBackground`), which the lightweight test environment never
		// starts, so any call in a freshly created test file otherwise resolves as
		// `UNRESOLVED_REFERENCE` even though the file's own PSI/declarations are visible. Register the
		// file's package metadata directly, synchronously, mirroring what `IndexCommand.ScanSourceFile`
		// does in production.
		val ktFile = call.containingKtFile
		runBlocking { env.ktSymbolIndex.fileIndex.upsert(ktFile.toMetadata(env.project, isIndexed = false)) }
		return analyzeMaybeDanglingForTest(ktFile) {
			val resolved = call.resolveToCall()?.successfulFunctionCallOrNull()
			action(resolved)
		}
	}
}
