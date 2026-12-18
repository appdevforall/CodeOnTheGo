package org.appdevforall.codeonthego.lsp.kotlin.actions

import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.get
import org.appdevforall.codeonthego.actions.requireEditor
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

class ImplementMembersAction : BaseKotlinCodeAction() {
	companion object {
		const val ID = "ide.editor.lsp.kt.implementMembers"
	}

	override var titleTextRes: Int = R.string.action_implement_members
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_KT_IMPLEMENT_MEMBERS
	override val id: String = ID
	override var label: String = ""

	// Intentionally no prepare() visibility gate: the action is visible on any Kotlin file (BaseKotlinCodeAction
	// only checks the file type) and simply produces no edit when the enclosing class/object has nothing to
	// implement. Deciding that up front needs a K2 analysis session, which is too costly for prepare() (UI
	// thread). Matches OrganizeImportsAction.

	override suspend fun execAction(data: ActionData): List<TextEdit> {
		val server = data.get<KotlinLanguageServer>() ?: return emptyList()
		val nioPath = data.requireFile().toPath()
		val offset = data.requireEditor().cursor.left
		val backend = server.currentBackend ?: return emptyList()
		// Ties the analysis to this action's coroutine: cancelling the action aborts the queued analysis.
		return backend.implementMembers(nioPath, offset, createJobCancelChecker())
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
				logger.warn("No language client set. Cannot implement members.")
				return
			}
		val file = data.requireFile()
		client.performCodeAction(
			CodeActionItem(
				title = label,
				changes = listOf(DocumentChange(file = file.toPath(), edits = result)),
				kind = CodeActionKind.QuickFix,
				command = Command("", ""), // stubs are emitted fully indented; no CMD_FORMAT_CODE (a Kotlin no-op)
			),
		)
	}
}
