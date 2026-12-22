package org.appdevforall.codeonthego.lsp.kotlin

import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.InlineVariablePlan
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.lsp.models.TextEdit
import org.appdevforall.codeonthego.progress.ICancelChecker
import java.nio.file.Path

/** One project's compiler. Created by KotlinPayload.createBackend; closed once, by close(). */
interface KotlinBackend {
	/** Blocks until the compiler is disposed. Called on the KotlinLspClose thread only. */
	fun close()

	fun updateLanguageClient(client: ILanguageClient?)

	/** Opens each of [files] in its environment if not open yet (old onReady body). */
	fun openFilesIfNeeded(files: List<Path>)

	fun refreshSources()

	// CompletionResult.EMPTY when no environment is found
	fun complete(params: CompletionParams): CompletionResult

	// ReferenceResult.empty()
	suspend fun findReferences(params: ReferenceParams): ReferenceResult

	// as the server today
	suspend fun findDefinition(params: DefinitionParams): DefinitionResult

	// as the server today
	suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp

	// NO_UPDATE
	fun diagnostics(
		file: Path,
		cancelChecker: ICancelChecker,
	): DiagnosticResult

	fun onFileOpen(file: Path)

	fun onFileContentChanged(file: Path)

	fun onFileClosed(file: Path)

	fun onFileSaved(file: Path)

	suspend fun onFileCreated(file: Path)

	suspend fun onFileChangedOnDisk(file: Path)

	suspend fun onFileRemoved(file: Path)

	/** Old onFileRenamed launch body from "val oldIsKotlinFile" on. */
	suspend fun onFileRenamed(
		from: Path,
		to: Path,
	)

	// emptyList()
	fun organizeImports(
		file: Path,
		cancelChecker: ICancelChecker,
	): List<TextEdit>

	// emptyList()
	fun implementMembers(
		file: Path,
		offset: Int,
		cancelChecker: ICancelChecker,
	): List<TextEdit>

	// ExtractionPlan.empty()
	fun extractVariablePlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractionPlan

	// ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)
	fun extractMethodPlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractMethodPlan

	// InlineVariablePlan.refused(InlineRefusal.CouldNotAnalyse)
	fun inlineVariablePlan(
		file: Path,
		offset: Int,
		documentVersion: Int,
		cancelChecker: ICancelChecker,
	): InlineVariablePlan
}
