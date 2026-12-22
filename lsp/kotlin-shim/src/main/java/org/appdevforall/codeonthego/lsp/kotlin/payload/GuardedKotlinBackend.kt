package org.appdevforall.codeonthego.lsp.kotlin.payload

import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.kotlin.KotlinBackend
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionRefusal
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.InlineRefusal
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

/**
 * A backend from the loaded payload. A class in it can still fail to link on first use; each
 * method then reports the failure through [onLinkage] and returns the fallback KotlinBackend
 * names, so no call site has to catch an Error. Other throwables pass through unchanged.
 *
 * Once [failed] (the load failed, here or in another backend), every method but [close] returns its
 * fallback without calling the delegate: the failure deleted the files its class loader reads.
 */
class GuardedKotlinBackend(
	private val delegate: KotlinBackend,
	private val failed: () -> Boolean,
	private val onLinkage: (LinkageError) -> Unit,
) : KotlinBackend {
	private inline fun <T> guard(
		fallback: () -> T,
		block: () -> T,
	): T {
		if (failed()) return fallback()
		return try {
			block()
		} catch (e: LinkageError) {
			onLinkage(e)
			fallback()
		}
	}

	// Still forwarded after a failure, so the backend can stop its own work.
	override fun close() =
		try {
			delegate.close()
		} catch (e: LinkageError) {
			onLinkage(e)
		}

	override fun updateLanguageClient(client: ILanguageClient?) = guard({}) { delegate.updateLanguageClient(client) }

	override fun openFilesIfNeeded(files: List<Path>) = guard({}) { delegate.openFilesIfNeeded(files) }

	override fun refreshSources() = guard({}) { delegate.refreshSources() }

	override fun complete(params: CompletionParams): CompletionResult = guard({ CompletionResult.EMPTY }) { delegate.complete(params) }

	override suspend fun findReferences(params: ReferenceParams): ReferenceResult =
		guard({ ReferenceResult.empty() }) { delegate.findReferences(params) }

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult =
		guard({ DefinitionResult.empty() }) { delegate.findDefinition(params) }

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp =
		guard({ SignatureHelp.empty() }) { delegate.signatureHelp(params) }

	override fun diagnostics(
		file: Path,
		cancelChecker: ICancelChecker,
	): DiagnosticResult = guard({ DiagnosticResult.NO_UPDATE }) { delegate.diagnostics(file, cancelChecker) }

	override fun onFileOpen(file: Path) = guard({}) { delegate.onFileOpen(file) }

	override fun onFileContentChanged(file: Path) = guard({}) { delegate.onFileContentChanged(file) }

	override fun onFileClosed(file: Path) = guard({}) { delegate.onFileClosed(file) }

	override fun onFileSaved(file: Path) = guard({}) { delegate.onFileSaved(file) }

	override suspend fun onFileCreated(file: Path) = guard({}) { delegate.onFileCreated(file) }

	override suspend fun onFileChangedOnDisk(file: Path) = guard({}) { delegate.onFileChangedOnDisk(file) }

	override suspend fun onFileRemoved(file: Path) = guard({}) { delegate.onFileRemoved(file) }

	override suspend fun onFileRenamed(
		from: Path,
		to: Path,
	) = guard({}) { delegate.onFileRenamed(from, to) }

	override fun organizeImports(
		file: Path,
		cancelChecker: ICancelChecker,
	): List<TextEdit> = guard({ emptyList() }) { delegate.organizeImports(file, cancelChecker) }

	override fun implementMembers(
		file: Path,
		offset: Int,
		cancelChecker: ICancelChecker,
	): List<TextEdit> = guard({ emptyList() }) { delegate.implementMembers(file, offset, cancelChecker) }

	override fun extractVariablePlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractionPlan =
		guard({ ExtractionPlan.empty() }) {
			delegate.extractVariablePlan(file, selectionStart, selectionEnd, documentVersion, cancelChecker)
		}

	override fun extractMethodPlan(
		file: Path,
		selectionStart: Int,
		selectionEnd: Int,
		documentVersion: Int?,
		cancelChecker: ICancelChecker,
	): ExtractMethodPlan =
		guard({ ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse) }) {
			delegate.extractMethodPlan(file, selectionStart, selectionEnd, documentVersion, cancelChecker)
		}

	override fun inlineVariablePlan(
		file: Path,
		offset: Int,
		documentVersion: Int,
		cancelChecker: ICancelChecker,
	): InlineVariablePlan =
		guard({ InlineVariablePlan.refused(InlineRefusal.CouldNotAnalyse) }) {
			delegate.inlineVariablePlan(file, offset, documentVersion, cancelChecker)
		}
}
