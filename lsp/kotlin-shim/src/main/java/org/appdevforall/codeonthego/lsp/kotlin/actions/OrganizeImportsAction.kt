package org.appdevforall.codeonthego.lsp.kotlin.actions

import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.get
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer
import org.appdevforall.codeonthego.lsp.models.CodeActionItem
import org.appdevforall.codeonthego.lsp.models.CodeActionKind
import org.appdevforall.codeonthego.lsp.models.Command
import org.appdevforall.codeonthego.lsp.models.DocumentChange
import org.appdevforall.codeonthego.lsp.models.TextEdit
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.tasks.createJobCancelChecker
import org.slf4j.LoggerFactory

class OrganizeImportsAction : BaseKotlinCodeAction() {
	override var titleTextRes: Int = R.string.action_organize_imports
	override val id: String = ID
	override var label: String = ""
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_KT_ORGANIZE_IMPORTS

	companion object {
		const val ID = "ide.editor.lsp.kt.organizeImports"

		private val logger = LoggerFactory.getLogger(OrganizeImportsAction::class.java)
	}

	override suspend fun execAction(data: ActionData): List<TextEdit> {
		val server = data.get<KotlinLanguageServer>() ?: return emptyList()
		val nioPath = data.requireFile().toPath()
		val backend = server.currentBackend ?: return emptyList()
		// Ties the analysis to this action's coroutine: cancelling the action aborts the queued analysis.
		return backend.organizeImports(nioPath, createJobCancelChecker())
	}

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		super.postExec(data, result)
		if (result !is List<*> || result.isEmpty()) return

		@Suppress("UNCHECKED_CAST")
		result as List<TextEdit>

		val client =
			data.languageClient ?: run {
				logger.warn("No language client set. Cannot organize imports.")
				return
			}
		val file = data.requireFile()
		client.performCodeAction(
			CodeActionItem(
				title = label,
				changes = listOf(DocumentChange(file = file.toPath(), edits = result)),
				kind = CodeActionKind.QuickFix,
				command = Command("", ""), // no post-action command (no CMD_FORMAT_CODE)
			),
		)
	}
}
