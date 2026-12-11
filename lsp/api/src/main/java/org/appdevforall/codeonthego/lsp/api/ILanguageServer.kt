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
package org.appdevforall.codeonthego.lsp.api

import org.appdevforall.codeonthego.lsp.debug.DebugClientConnectionResult
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.lsp.models.FormatCodeParams
import org.appdevforall.codeonthego.lsp.models.LSPFailure
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.api.Workspace
import java.nio.file.Path

/**
 * A language server provides API for providing functions related to a specific file type.
 *
 * @author Akash Yadav
 */
interface ILanguageServer {
	val serverId: String

	/**
	 * Get the instance of the language client connected to this server.
	 *
	 * @return The language client.
	 */
	val client: ILanguageClient?

	/**
	 * Get the instance of the debug adapter connected to this server. Can be `null` if this language
	 * server doesn't support debugging.
	 */
	val debugAdapter: IDebugAdapter?
		get() = null

	/**
	 * Whether a breakpoint set in [file] can ever bind.
	 *
	 * Asked per file rather than per server because a server can own sources that are not all
	 * debuggable: the Kotlin server also serves `.kts`, which compiles to no class the VM will load.
	 * Answering `true` for one of those draws a breakpoint the debug adapter can never resolve, and
	 * nothing downstream reports why.
	 *
	 * Defaults to owning a [debugAdapter]. A server may override this to `true` while leaving
	 * [debugAdapter] null: a single JVM debug session serves every language in the project, so one
	 * server hosts the adapter and the rest share it.
	 */
	fun supportsDebugging(file: Path): Boolean = debugAdapter != null

	/**
	 * Called by client to notify the server to shutdown. Language servers must release all the
	 * resources in use.
	 *
	 * Called once when the project closes (normally from the editor's `onPause` while it finishes) or
	 * when the server is unregistered, and never on an activity recreation. It must not block. The project's indexes may close at any time after
	 * it returns; reads of a closed index return empty results. After this is called, clients must
	 * re-initialize the server.
	 */
	fun shutdown()

	/**
	 * Set the client to whom notifications and events must be sent.
	 *
	 * @param client The client to set.
	 */
	fun connectClient(client: ILanguageClient?)

	/**
	 * Set the debugger client.
	 *
	 * @param client The debugger client.
	 */
	suspend fun connectDebugClient(client: IDebugClient): DebugClientConnectionResult =
		debugAdapter?.connectDebugClient(client) ?: DebugClientConnectionResult.Success

	/**
	 * Apply settings to the language server. It's up to the language server how it applies these
	 * settings to the language service providers.
	 *
	 * @param settings The new settings to use. Pass `null` to use default settings.
	 */
	fun applySettings(settings: IServerSettings?)

	/**
	 * Setup this language server with the given project. Servers are not expected to keep a reference
	 * to the provided project. Instead, use
	 * [getRootProject()][org.appdevforall.codeonthego.projects.IProjectManager.workspace] to
	 * obtain the project instance.
	 *
	 * @param workspace The initialized project.
	 */
	fun setupWithProject(workspace: Workspace)

	/**
	 * Compute code completions for the given completion params.
	 *
	 * @param params        The completion params.
	 * @param cancelChecker
	 * @return The completion provider.
	 */
	fun complete(params: CompletionParams?): CompletionResult

	/**
	 * Find references using the given params.
	 *
	 * @param params        The params to use for computing references.
	 * @param cancelChecker
	 * @return The result of the computation.
	 */
	suspend fun findReferences(params: ReferenceParams): ReferenceResult

	/**
	 * Find definition using the given params.
	 *
	 * @param params        The params to use for computing the definition.
	 * @param cancelChecker
	 * @return The result of the computation.
	 */
	suspend fun findDefinition(params: DefinitionParams): DefinitionResult

	/**
	 * Request the server to provide an expanded selection range for the current selection.
	 *
	 * @param params The params for computing the expanded selection range.
	 * @return The expanded range or same selection range if computation was failed.
	 */
	suspend fun expandSelection(params: ExpandSelectionParams): Range

	/**
	 * Compute signature help with the given params.
	 *
	 * @param params The params to compute signature help.
	 * @return The signature help.
	 */
	suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp

	/**
	 * Analyze the given file and provide diagnostics from the analyze result.
	 *
	 * @param file The file to analyze.
	 * @return The diagnostic result. Points to [DiagnosticResult.NO_UPDATE] if no diagnotic
	 * items are available.
	 */
	suspend fun analyze(file: Path): DiagnosticResult

	/**
	 * Format the given source code input.
	 *
	 * @param params The code formatting parameters.
	 * @return The formatted source.
	 */
	fun formatCode(params: FormatCodeParams?): CodeFormatResult = CodeFormatResult(false, mutableListOf())

	/**
	 * Handle failure caused by LSP
	 *
	 * @param failure [LSPFailure] describing the failure.
	 * @return `true` if the failure was handled. `false` otherwise.
	 */
	fun handleFailure(failure: LSPFailure?): Boolean = false
}
