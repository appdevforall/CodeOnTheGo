/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.appdevforall.codeonthego.lsp.java.compiler

import jdkx.tools.JavaFileObject
import kotlinx.coroutines.CancellationException
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.javac.services.CancelAbort
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider
import org.appdevforall.codeonthego.lsp.internal.model.CachedCompletion
import org.appdevforall.codeonthego.lsp.java.CompletionCacheGuard
import org.appdevforall.codeonthego.lsp.java.JavaCompilerProvider
import org.appdevforall.codeonthego.lsp.java.actions.JavaCodeActionsMenu
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSession
import org.appdevforall.codeonthego.lsp.java.models.JavaServerSettings
import org.appdevforall.codeonthego.lsp.java.parser.ts.TSJavaParser
import org.appdevforall.codeonthego.lsp.java.parser.ts.isTSJavaParserInUse
import org.appdevforall.codeonthego.lsp.java.providers.CodeFormatProvider
import org.appdevforall.codeonthego.lsp.java.providers.CompletionProvider
import org.appdevforall.codeonthego.lsp.java.providers.DefinitionProvider
import org.appdevforall.codeonthego.lsp.java.providers.JavaDiagnosticProvider
import org.appdevforall.codeonthego.lsp.java.providers.JavaSelectionProvider
import org.appdevforall.codeonthego.lsp.java.providers.ReferenceProvider
import org.appdevforall.codeonthego.lsp.java.providers.SignatureProvider
import org.appdevforall.codeonthego.lsp.java.utils.CancelChecker.Companion.isCancelled
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.lsp.models.FormatCodeParams
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.lsp.util.LSPEditorActions
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.IProjectManager.Companion.getInstance
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.projects.api.Workspace
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Implements [IJavaCompilerSession] on the isolated side of the DexClassLoader boundary --
 * everything [JavaLanguageServer][org.appdevforall.codeonthego.lsp.java.JavaLanguageServer]'s
 * complete/findReferences/findDefinition/expandSelection/signatureHelp/analyze/onContentChange
 * bodies used to do directly, before javac moved out of the main dex (ADFA-5053).
 */
class JavaCompilerSessionImpl : IJavaCompilerSession {
	private val completionProvider = CompletionProvider()
	private val diagnosticProvider = JavaDiagnosticProvider()

	/**
	 * The last completion result, guarded against a reset racing its own store. Read from
	 * completion requests and reset from the indexing-state collector, so it crosses threads.
	 */
	private val completionCache = CompletionCacheGuard()

	private val settings get() = JavaServerSettings.getInstance()

	override fun resetProject(workspace: Workspace) {
		JavaCompilerService.NO_MODULE_COMPILER.destroy()
		val fileManagersClosed = SourceFileManager.clearCache()

		// Clear cached JAR file system for R.jar. Using the cached instance will result in
		// completions not being updated for updated resources.
		// TODO Clearing caches for JAR files ending with '/R.jar' is probably not a good idea --
		//  maybe this could be improved by using data from the AndroidModule project model.
		// With them go the superseded file systems. The managers closed above may still read either kind
		// until they are closed.
		val staleFileSystems = CachingJarFileSystemProvider.detachForPaths { path: String -> path.endsWith("/R.jar") }
		fileManagersClosed.whenComplete { _, _ -> CachingJarFileSystemProvider.closeAll(staleFileSystems) }

		JavaCompilerProvider.getInstance().destroy()

		for (subModule in workspace.subProjects) {
			if (subModule !is ModuleProject || subModule.path == workspace.rootProject.path) {
				continue
			}
			SourceFileManager.forModule(subModule)
		}
	}

	override fun registerCodeActions() {
		LSPEditorActions.ensureActionsMenuRegistered(JavaCodeActionsMenu)
	}

	override fun unregisterCodeActions() {
		LSPEditorActions.ensureActionsMenuUnregistered(JavaCodeActionsMenu)
	}

	override fun close(): CompletableFuture<Void> {
		var fileManagersClosed: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
		// Mirrors resetProject(): NO_MODULE_COMPILER accumulates state via onContentChange()'s
		// unconditional onDocumentChange() calls too, and each session now owns its own
		// discardable DexClassLoader -- nothing can reach back to release it once replaced.
		tearDown("no-module compiler") { JavaCompilerService.NO_MODULE_COMPILER.destroy() }
		tearDown("javac compilers") { JavaCompilerProvider.getInstance().destroy() }
		tearDown("source file managers") { fileManagersClosed = SourceFileManager.clearCache() }
		// Asked only then: a compile that still runs can be the first to use the parser.
		fileManagersClosed.whenComplete { _, _ ->
			if (isTSJavaParserInUse) tearDown("tree-sitter parser") { closeParserOnceFree() }
		}
		return fileManagersClosed
	}

	/**
	 * Closes this session's [TSJavaParser]. The app-wide EventBus holds it, and through it the
	 * session's DexClassLoader, until it is closed. A later session gets its own class loader, and so
	 * its own parser.
	 *
	 * A compile parses with it, so it must wait for any still running: the caller waits for the module
	 * file managers, and this waits for the no-module one, which is never closed. Never blocks.
	 */
	private fun closeParserOnceFree() {
		val lock = SourceFileManager.NO_MODULE.compileLock()
		if (lock.tryLock()) {
			try {
				TSJavaParser.close()
			} finally {
				lock.unlock()
			}
			return
		}
		thread(isDaemon = true, name = "TSJavaParserClose") {
			lock.withLock { tearDown("tree-sitter parser") { TSJavaParser.close() } }
		}
	}

	/** Logs instead of throwing, so one failing step of [close] does not skip the others. */
	private inline fun tearDown(
		what: String,
		step: () -> Unit,
	) {
		try {
			step()
		} catch (e: Throwable) {
			log.warn("Failed to tear down {} on close", what, e)
		}
	}

	private fun getCompiler(file: Path?): JavaCompilerService {
		val module =
			ProjectManagerImpl.getInstance().findModuleForFile(file ?: return JavaCompilerService.NO_MODULE_COMPILER)
				?: return JavaCompilerService.NO_MODULE_COMPILER
		return JavaCompilerProvider.get(module, file)
	}

	override fun complete(params: CompletionParams): CompletionResult {
		val compiler = getCompiler(params.file)
		if (!completionProvider.canComplete(params.file)) {
			return CompletionResult.EMPTY
		}

		if (diagnosticProvider.isAnalyzing()) {
			log.warn("Cancelling source code analysis due to completion request")
			diagnosticProvider.cancel()
		}

		val generationAtStart = completionCache.currentGeneration()
		completionProvider.reset(
			compiler,
			settings,
			completionCache.cachedCompletion,
		) { candidate: CachedCompletion ->
			completionCache.store(candidate, generationAtStart)
		}

		return completionProvider.complete(params)
	}

	override fun onIndexingFinished() = completionCache.reset()

	override suspend fun findReferences(params: ReferenceParams): ReferenceResult =
		translatingCancelAbort {
			val compiler = getCompiler(params.file)
			ReferenceProvider(compiler, params.cancelChecker).findReferences(params)
		}

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult =
		translatingCancelAbort {
			val compiler = getCompiler(params.file)
			DefinitionProvider(compiler, settings, params.cancelChecker).findDefinition(params)
		}

	override suspend fun expandSelection(params: ExpandSelectionParams): Range =
		translatingCancelAbort {
			val compiler = getCompiler(params.file)
			JavaSelectionProvider(compiler).expandSelection(params)
		}

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp =
		translatingCancelAbort {
			val compiler = getCompiler(params.file)
			SignatureProvider(compiler, params.cancelChecker).signatureHelp(params)
		}

	override suspend fun analyze(file: Path): DiagnosticResult = translatingCancelAbort { diagnosticProvider.analyze(file) }

	/**
	 * javac's cancellation signal, [CancelAbort], is thrown deep inside the isolated fork
	 * (`NBAttr`/`NBParserFactory`/`NBEnter`/`NBMemberEnter` via `CancelService.abortIfCanceled`)
	 * and is only classloader-identity-safe to recognize on this, the side that threw it --
	 * resident callers (`JavaLanguageServer`, `IDEEditor`) can't `is CancelAbort` it, and
	 * previously silently lost that recognition entirely when it crossed back out unwrapped
	 * (they'd log a routine cancellation as a real failure). Translating it here, into
	 * [CancellationException] -- a single resident copy safe to check from either side, per
	 * `compileOnly(libs.common.kotlin.coroutines.core)` in this module's build file -- restores
	 * that recognition across the boundary.
	 */
	private inline fun <T> translatingCancelAbort(block: () -> T): T =
		try {
			block()
		} catch (e: CancelAbort) {
			throw CancellationException("javac operation was cancelled", e)
		}

	override fun onContentChange(event: DocumentChangeEvent) {
		// TODO Find an alternative to efficiently update changeDelta in JavaCompilerService instance
		JavaCompilerService.NO_MODULE_COMPILER.onDocumentChange(event)
		val module = getInstance().findModuleForFile(event.changedFile)
		val changedScope = module?.artifactScopeOf(event.changedFile)
		if (module != null && changedScope != null) {
			JavaCompilerProvider.getInstance().forModule(module, changedScope).onDocumentChange(event)
			// Scopes that compile against the changed one (tests against main or fixtures) are stale now.
			JavaCompilerProvider.getInstance().invalidateScopesSeeing(module, changedScope)
		}
	}

	override fun formatCode(params: FormatCodeParams?): CodeFormatResult = CodeFormatProvider(settings).format(params)

	override fun handleCompletionFailure(error: Throwable?): Boolean {
		if (isCancelled(error)) {
			return true
		}
		JavaCompilerProvider.getInstance().destroy()
		return true
	}

	override fun onFileClosed(file: Path) {
		diagnosticProvider.clearTimestamp(file)
	}

	override fun findSourceFilePath(
		module: ModuleProject,
		className: String,
	): String? {
		val fo = JavaCompilerProvider.get(module).findAnywhere(className).orElse(null) ?: return null
		if (fo.kind != JavaFileObject.Kind.SOURCE || fo !is SourceFileObject) {
			return null
		}
		return fo.name
	}

	companion object {
		private val log = LoggerFactory.getLogger(JavaCompilerSessionImpl::class.java)
	}
}
