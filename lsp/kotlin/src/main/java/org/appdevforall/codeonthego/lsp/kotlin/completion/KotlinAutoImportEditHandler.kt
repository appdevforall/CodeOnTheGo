package org.appdevforall.codeonthego.lsp.kotlin.completion

import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.lsp.kotlin.utils.AnalysisContext
import org.appdevforall.codeonthego.lsp.kotlin.utils.insertImport
import org.appdevforall.codeonthego.lsp.models.ClassCompletionData
import org.appdevforall.codeonthego.lsp.models.CompletionItem
import org.appdevforall.codeonthego.lsp.models.TextEdit
import org.jetbrains.kotlin.psi.KtFile

internal class KotlinAutoImportEditHandler(
	analysisContext: AnalysisContext,
	private val symbolToImport: JvmSymbol? = null,
) : AdvancedKotlinEditHandler(analysisContext) {
	context(ctx: AnalysisContext)
	override fun computeEdits(
		ktFile: KtFile,
		item: CompletionItem,
	): List<TextEdit> {
		val fqnToImport =
			symbolToImport?.fqName
				?: (item.data as? ClassCompletionData)?.className
				?: return emptyList()

		return insertImport(ktFile, fqnToImport)
	}
}
