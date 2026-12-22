package org.appdevforall.codeonthego.lsp.kotlin.actions

import android.content.Context
import android.view.View
import android.widget.ListView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.get
import org.appdevforall.codeonthego.actions.has
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.newDialogBuilder
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer
import org.appdevforall.codeonthego.lsp.kotlin.diagnostic.DiagnosticAction
import org.appdevforall.codeonthego.lsp.models.CodeActionItem
import org.appdevforall.codeonthego.lsp.models.CodeActionKind
import org.appdevforall.codeonthego.lsp.models.Command
import org.appdevforall.codeonthego.lsp.models.DiagnosticItem
import org.appdevforall.codeonthego.lsp.models.DocumentChange
import org.appdevforall.codeonthego.lsp.models.TextEdit
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.applyLongPressRecursively
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfo

class AddImportAction : BaseKotlinCodeAction() {
	companion object {
		const val ID = "ide.editor.lsp.kt.diagnostics.addImport"
	}

	override var titleTextRes: Int = R.string.action_import_classes
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_KT_IMPORT_CLASS

	override val id: String = ID
	override var label: String = ""

	override fun prepare(data: ActionData) {
		super.prepare(data)

		if (!visible || !data.has<DiagnosticItem>()) {
			markInvisible()
			return
		}

		/*
		 * Optimistic visibility: decide from the in-memory unresolved-reference marker only. The
		 * importable-classifier resolution runs in the background execAction; doing it here would be
		 * main-thread SQLite I/O, because fillMenu() calls prepare() synchronously on the UI thread.
		 */
		val resolveReferenceActionDiagnostic =
			data.findDiagnosticExtra<DiagnosticAction.ResolveReference>()
		if (resolveReferenceActionDiagnostic == null) {
			markInvisible()
			return
		}
	}

	override suspend fun execAction(data: ActionData): Any {
		val (_, extra) =
			data.findDiagnosticExtra<DiagnosticAction.ResolveReference>()
				?: return ImportCandidates.Found(emptyMap())

		val (env, action) = extra
		val nioPath = data.requireFile().toPath()
		return withContext(Dispatchers.IO) {
			data.get<KotlinLanguageServer>()?.payload?.importCandidates(env, nioPath, action.referenceName)
				?: ImportCandidates.Found(emptyMap())
		}
	}

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		super.postExec(data, result)

		if (result is ImportCandidates.FileChanged) {
			flashInfo(R.string.msg_import_file_changed)
			return
		}

		if (result !is ImportCandidates.Found) {
			return
		}

		val candidates = result.edits
		if (candidates.isEmpty()) {
			logger.warn("No classifiers to import.")
			flashError(R.string.msg_no_imports_found)
			return
		}

		val client =
			data.languageClient
				?: run {
					logger.warn("No language client set. Cannot complete action.")
					return
				}

		val file = data.requireFile()
		val nioPath = file.toPath()
		val actions =
			candidates
				.map { (fqName, edits) ->
					CodeActionItem(
						title = fqName,
						changes = listOf(DocumentChange(file = nioPath, edits = edits)),
						kind = CodeActionKind.QuickFix,
						command = Command.CMD_FORMAT_CODE,
					)
				}

		when (actions.size) {
			0 -> {
				logger.error("No code actions found. Cannot completion action.")
			}

			1 -> {
				client.performCodeAction(actions[0])
			}

			else -> {
				showImportChooser(data, actions, client)
			}
		}
	}

	/**
	 * Shows the import chooser and makes every part of it long-pressable for help.
	 *
	 * [applyLongPressRecursively] skips [ListView] subtrees, so the item list needs its own
	 * listener -- the dialog chrome and the rows are wired separately (ADFA-4510).
	 */
	private fun showImportChooser(
		data: ActionData,
		actions: List<CodeActionItem>,
		client: ILanguageClient,
	) {
		val context = data[Context::class.java] ?: return
		val dialog =
			newDialogBuilder(data)
				.setTitle(label)
				.setItems(actions.map { it.title }.toTypedArray()) { dialog, which ->
					dialog.dismiss()
					actions.getOrNull(which)?.also { client.performCodeAction(it) }
						?: run {
							logger.error("Index $which is out of bounds for actions of size ${actions.size}")
						}
				}.create()

		dialog.listView?.setOnItemLongClickListener { _, view, _, _ ->
			showDialogTooltip(context, view)
			true
		}

		dialog.setOnShowListener {
			val root = dialog.window?.decorView ?: return@setOnShowListener
			root.applyLongPressRecursively {
				showDialogTooltip(context, root)
				true
			}
		}

		dialog.show()
	}

	private fun showDialogTooltip(
		context: Context,
		anchor: View,
	) {
		TooltipManager.showIdeCategoryTooltip(
			context,
			anchor,
			TooltipTag.EDITOR_CODE_ACTIONS_KT_IMPORT_CLASS_DIALOG,
		)
	}
}

/**
 * The outcome of resolving import candidates.
 *
 * The two are distinct at the UI: [Found] with no entries means the reference names nothing
 * importable, while [FileChanged] means candidates were found and then discarded because the buffer
 * moved out from under the offsets they were measured against.
 */
sealed interface ImportCandidates {
	/** The import edits for each candidate, keyed by fully-qualified name. */
	data class Found(
		val edits: Map<String, List<TextEdit>>,
	) : ImportCandidates

	/** The buffer moved while the candidates were being computed, so the edits were dropped. */
	data object FileChanged : ImportCandidates
}
