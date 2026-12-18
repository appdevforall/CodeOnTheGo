package org.appdevforall.codeonthego.lsp.kotlin

import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeImplementMembersEdit
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeOrganizeEdit
import org.appdevforall.codeonthego.lsp.kotlin.compiler.Compiler
import org.appdevforall.codeonthego.lsp.kotlin.completion.codeComplete
import org.appdevforall.codeonthego.lsp.kotlin.navigation.findDefinitionAt
import org.appdevforall.codeonthego.lsp.kotlin.navigation.findUsagesAt
import org.appdevforall.codeonthego.lsp.kotlin.signaturehelp.doSignatureHelp
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionRefusal
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.InlineRefusal
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.InlineVariablePlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.buildExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.buildExtractionPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.buildInlineVariablePlan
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
import org.appdevforall.codeonthego.utils.DocumentUtils
import java.nio.file.Path

/** [KotlinBackend] over the in-process [Compiler]; internal because [Compiler] is. */
internal class KotlinBackendImpl(
	private val compiler: Compiler,
) : KotlinBackend {
	override fun close() = compiler.close()

	override fun updateLanguageClient(client: ILanguageClient?) = compiler.updateLanguageClient(client)

	override fun openFilesIfNeeded(files: List<Path>) {
		// Already open files get no open event.
		files.forEach { file ->
			compiler
				.compilationEnvironmentFor(file)
				?.openFileIfNeeded(file)
		}
	}

	override fun refreshSources() = compiler.refreshSources()

	override fun complete(params: CompletionParams): CompletionResult =
		compiler
			.compilationEnvironmentFor(params.file)
			?.let { context(it) { codeComplete(params) } }
			?: CompletionResult.EMPTY

	override suspend fun findReferences(params: ReferenceParams): ReferenceResult =
		compiler
			.compilationEnvironmentFor(params.file)
			?.let { context(it) { findUsagesAt(params) } }
			?: ReferenceResult.empty()

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult =
		compiler
			.compilationEnvironmentFor(params.file)
			?.let { context(it) { findDefinitionAt(params) } }
			?: DefinitionResult.empty()

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp =
		compiler
			.compilationEnvironmentFor(params.file)
			?.let { context(it) { doSignatureHelp(params) } }
			?: SignatureHelp.empty()

	override fun diagnostics(
		file: Path,
		cancelChecker: ICancelChecker,
	): DiagnosticResult =
		compiler
			.compilationEnvironmentForKotlinPath(file)
			?.diagnosticsFor(file, cancelChecker)
			?: DiagnosticResult.NO_UPDATE

	override fun onFileOpen(file: Path) {
		compiler
			.compilationEnvironmentFor(file)
			?.onFileOpen(file)
	}

	override fun onFileContentChanged(file: Path) {
		compiler
			.compilationEnvironmentFor(file)
			?.onFileContentChanged(file)
	}

	override fun onFileClosed(file: Path) {
		compiler
			.compilationEnvironmentFor(file)
			?.onFileClosed(file)
	}

	override fun onFileSaved(file: Path) {
		compiler
			.compilationEnvironmentFor(file)
			?.onFileSaved(file)
	}

	override suspend fun onFileCreated(file: Path) {
		runCatching { compiler.compilationEnvironmentFor(file) }
			.getOrNull()
			?.onFileCreated(file)
	}

	override suspend fun onFileChangedOnDisk(file: Path) {
		runCatching { compiler.compilationEnvironmentFor(file) }
			.getOrNull()
			?.onFileChangedOnDisk(file)
	}

	override suspend fun onFileRemoved(file: Path) {
		runCatching { compiler.compilationEnvironmentForKotlinPath(file) }
			.getOrNull()
			?.onFileRemoved(file)
	}

	override suspend fun onFileRenamed(
		from: Path,
		to: Path,
	) {
		val fromPath = from
		val toPath = to
		// The old path no longer exists, so only its extension can say it was Kotlin.
		val oldIsKotlinFile = DocumentUtils.hasKotlinExtension(fromPath)
		val newIsKotlinFile = DocumentUtils.isKotlinFile(toPath)

		if (!oldIsKotlinFile && newIsKotlinFile) {
			// only the new file is a Kotlin file
			// so just submit it for indexing
			compiler
				.compilationEnvironmentFor(toPath)
				?.onFileCreated(toPath)
			return
		}

		if (oldIsKotlinFile && !newIsKotlinFile) {
			// only the old file was a Kotlin file
			// so just remove it from the index
			compiler
				.compilationEnvironmentForKotlinPath(fromPath)
				?.onFileRemoved(fromPath)
			return
		}

		// Path-based, so a .kts side yields no environment instead of the kind-based overload's throw.
		val fromEnv = runCatching { compiler.compilationEnvironmentForKotlinPath(fromPath) }.getOrNull()
		val toEnv = runCatching { compiler.compilationEnvironmentForKotlinPath(toPath) }.getOrNull()

		if (fromEnv != null && fromEnv == toEnv) {
			// file was renamed within the same compilation environment
			toEnv.onFileMoved(fromPath, toPath)
			return
		}

		// file may have been moved from one compilation environment to another
		// remove from old env's index
		// and submit to the new env for indexing
		fromEnv?.onFileRemoved(fromPath)
		toEnv?.onFileCreated(toPath)
	}

	override fun organizeImports(
		file: Path,
		cancelChecker: ICancelChecker,
	): List<TextEdit> =
		compiler
			.compilationEnvironmentFor(file)
			?.let { computeOrganizeEdit(it, file, cancelChecker) }
			?: emptyList()

	override fun implementMembers(
		file: Path,
		offset: Int,
		cancelChecker: ICancelChecker,
	): List<TextEdit> =
		compiler
			.compilationEnvironmentFor(file)
			?.let { computeImplementMembersEdit(it, file, offset, cancelChecker) }
			?: emptyList()

	override fun extractVariablePlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractionPlan =
		compiler
			.compilationEnvironmentFor(file)
			?.let { buildExtractionPlan(it, file, selectionStart, selectionEnd, documentVersion, cancelChecker) }
			?: ExtractionPlan.empty()

	override fun extractMethodPlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractMethodPlan =
		compiler
			.compilationEnvironmentFor(file)
			?.let { buildExtractMethodPlan(it, file, selectionStart, selectionEnd, documentVersion, cancelChecker) }
			?: ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)

	override fun inlineVariablePlan(
		file: Path,
		offset: Int,
		documentVersion: Int,
		cancelChecker: ICancelChecker,
	): InlineVariablePlan =
		compiler
			.compilationEnvironmentFor(file)
			?.let { buildInlineVariablePlan(it, file, offset, documentVersion, cancelChecker) }
			?: InlineVariablePlan.refused(InlineRefusal.CouldNotAnalyse)
}
