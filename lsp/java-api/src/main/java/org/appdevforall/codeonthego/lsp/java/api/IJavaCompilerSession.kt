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
package org.appdevforall.codeonthego.lsp.java.api

import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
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
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.projects.api.Workspace
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/**
 * Bridge to the isolated javac session, loaded lazily via `DexClassLoader` on the first
 * real `.java`-file interaction (see `JavaCompilerLoader`) instead of being always resident
 * in the main app dex. Exposes the LSP operations directly rather than a `getCompiler()`
 * accessor, since the underlying `JavaCompilerService`/`Provider` types live entirely on
 * the isolated side of the classloader boundary.
 */
interface IJavaCompilerSession {
	/**
	 * Runs the deferred javac project reset for [workspace]: destroys the no-module and
	 * per-module compilers, clears file-manager and R.jar caches, and re-caches classpath
	 * locations for every submodule. Mirrors what `setupWithProject` used to do eagerly.
	 */
	fun resetProject(workspace: Workspace)

	/** Registers the Java code-actions menu. Deferred here since it needs classes from the isolated dex. */
	fun registerCodeActions()

	/**
	 * Removes this session's code actions from the shared editor actions menu. Call this on
	 * shutdown -- otherwise a dead session's action objects (bound to a now-closed
	 * `DexClassLoader`) stay wired into the app-wide menu and can later execute against a
	 * different session's data, throwing `ClassCastException` on same-named-but-differently
	 * -loaded classes.
	 */
	fun unregisterCodeActions()

	fun complete(params: CompletionParams): CompletionResult

	/** Drops the cached completion, which can miss symbols the class index has gained since. */
	fun onIndexingFinished()

	suspend fun findReferences(params: ReferenceParams): ReferenceResult

	suspend fun findDefinition(params: DefinitionParams): DefinitionResult

	suspend fun expandSelection(params: ExpandSelectionParams): Range

	suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp

	suspend fun analyze(file: Path): DiagnosticResult

	fun onContentChange(event: DocumentChangeEvent)

	/** Clears the diagnostics-analysis timestamp tracked for [file] when it's closed. */
	fun onFileClosed(file: Path)

	fun formatCode(params: FormatCodeParams?): CodeFormatResult

	/**
	 * Handles a completion failure: distinguishes a genuine cancellation (checked here, not on
	 * the resident side, since the thrown exception type is only classloader-identity-safe to
	 * check from the same side that threw it) from a real error, destroying per-module compilers
	 * in the latter case so the next request rebuilds them. Always returns `true` (failure was
	 * handled), matching `ILanguageServer.handleFailure`'s contract.
	 */
	fun handleCompletionFailure(error: Throwable?): Boolean

	/**
	 * Resolves the source file path for [className] within [module], for the JDWP debugger's
	 * breakpoint/stack-frame-to-source mapping (`ModelUtils.asLspLocation`). Returns the raw
	 * path rather than a `SourceFileObject`, since that type lives only on this side of the
	 * classloader boundary.
	 */
	fun findSourceFilePath(
		module: ModuleProject,
		className: String,
	): String?

	/**
	 * Releases everything javac holds. Never throws and never waits: the returned future completes
	 * once every file manager is closed, which for one whose compile is still running is when that
	 * compile ends. Until then the compile reads class files through the shared JAR file systems, so
	 * the caller must not close those first.
	 */
	fun close(): CompletableFuture<Void>
}
