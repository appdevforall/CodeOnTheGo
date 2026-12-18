package org.appdevforall.codeonthego.lsp.kotlin.actions

import android.content.Context
import android.view.View
import android.widget.ListView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.newDialogBuilder
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.kotlin.compiler.AbstractCompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.diagnostic.DiagnosticAction
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyKind
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.kotlin.utils.findNullableMemberAccess
import org.appdevforall.codeonthego.lsp.kotlin.utils.nullSafetyVariants
import org.appdevforall.codeonthego.lsp.models.CodeActionItem
import org.appdevforall.codeonthego.lsp.models.CodeActionKind
import org.appdevforall.codeonthego.lsp.models.Command
import org.appdevforall.codeonthego.lsp.models.DocumentChange
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.applyLongPressRecursively
import java.nio.file.Path

/**
 * Offers null-safety quick fixes on an UNSAFE_CALL diagnostic (`receiver.selector` where `receiver`
 * is nullable): assert non-null (`!!`), safe call (`?.`), or an Elvis fallback (`?:`). Each is a
 * separate suggestion. Diagnostic-driven, mirroring [AddImportAction].
 *
 * Scope is deliberately the dot-qualified member-access case (UNSAFE_CALL). The sibling unsafe-call
 * factories (implicit-invoke/infix/operator) sit on other PSI shapes and would need different
 * rewrites; nullable type-mismatch (assignment/return/argument) is a different fix entirely. Both
 * are out of scope here.
 */
class NullSafetyAction : BaseKotlinCodeAction() {
	companion object {
		const val ID = "ide.editor.lsp.kt.diagnostics.nullSafety"
	}

	override var titleTextRes: Int = R.string.action_null_safety_fixes
	override val id: String = ID
	override var label: String = ""
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_KT_NULL_SAFETY_FIX

	override fun prepare(data: ActionData) {
		super.prepare(data)

		val nullSafetyFixDiagnostic =
			data.findDiagnosticExtra<DiagnosticAction.NullSafetyFix>()

		if (!visible || nullSafetyFixDiagnostic == null) {
			markInvisible()
			return
		}
	}

	override suspend fun execAction(data: ActionData): List<NullSafetyVariant> =
		runCatching {
			val (diagnostic, extra) =
				data.findDiagnosticExtra<DiagnosticAction.NullSafetyFix>()
					?: return emptyList()

			val nioPath = data.requireFile().toPath()

			// Off the main thread: acquiring the pin resolves the file first, which can block on a refresh.
			withContext(Dispatchers.IO) {
				computeNullSafetyVariants(
					extra.env as AbstractCompilationEnvironment,
					nioPath,
					diagnostic.range.start.requireIndex(),
					diagnostic.range.end.requireIndex(),
				)
			}
		}.getOrElse { e ->
			if (e is CancellationException) throw e
			logger.warn("Failed to compute null-safety fixes", e)
			emptyList()
		}

	/**
	 * The null-safety rewrites for the nullable member access spanning [startOffset] to [endOffset].
	 *
	 * Blocking: pinning the file resolves it first, so callers must stay off the main thread
	 * ([execAction] wraps it in [Dispatchers.IO]). Returns an empty list when the span names no
	 * nullable access, and when the pinned text is behind the buffer.
	 */
	internal fun computeNullSafetyVariants(
		env: AbstractCompilationEnvironment,
		nioPath: Path,
		startOffset: Int,
		endOffset: Int,
	): List<NullSafetyVariant> =
		env.ktSymbolIndex.withLiveKtFile(nioPath) { live ->
			if (live.isStale) {
				// Joining another feature's scope hands over text older than the buffer, and these variants
				// carry raw PSI offsets that nothing downstream re-checks against the document.
				logger.debug("skipping null-safety fixes for {}: pinned text is behind the buffer", nioPath)
				return@withLiveKtFile emptyList()
			}

			val variants =
				live.read { ktFile ->
					val qe = findNullableMemberAccess(ktFile, startOffset, endOffset) ?: return@read emptyList()
					nullSafetyVariants(qe)
				}

			if (live.isStale) {
				// Resolving the file and taking the read lock can both block long enough for the user to
				// type, and these variants carry raw PSI offsets that nothing downstream re-checks.
				logger.debug("dropping null-safety fixes for {}: buffer moved while computing", nioPath)
				return@withLiveKtFile emptyList()
			}

			variants
		} ?: emptyList()

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		super.postExec(data, result)
		if (result !is List<*> || result.isEmpty()) return

		@Suppress("UNCHECKED_CAST")
		result as List<NullSafetyVariant>

		val client =
			data.languageClient ?: run {
				logger.warn("No language client set. Cannot apply null-safety fix.")
				return
			}
		val context = data.requireContext()
		val nioPath = data.requireFile().toPath()

		val actions =
			result.map { variant ->
				CodeActionItem(
					title = context.getString(variant.kind.titleRes),
					changes = listOf(DocumentChange(file = nioPath, edits = variant.edits)),
					kind = CodeActionKind.QuickFix,
					command = Command("", ""), // no post-action command (edits are already final)
				)
			}

		when (actions.size) {
			0 -> {
				return
			}

			1 -> {
				client.performCodeAction(actions[0])
			}

			else -> {
				showFixChooser(data, context, actions, client)
			}
		}
	}

	/**
	 * Shows the fix chooser and makes every part of it long-pressable for help.
	 *
	 * [applyLongPressRecursively] skips [ListView] subtrees, so the item list needs its own
	 * listener -- the dialog chrome and the rows are wired separately (ADFA-4510).
	 */
	private fun showFixChooser(
		data: ActionData,
		context: Context,
		actions: List<CodeActionItem>,
		client: ILanguageClient,
	) {
		val dialog =
			newDialogBuilder(data)
				.setTitle(label)
				.setItems(actions.map { it.title }.toTypedArray()) { dialog, which ->
					dialog.dismiss()
					actions.getOrNull(which)?.also { client.performCodeAction(it) }
						?: logger.error("Index $which is out of bounds for actions of size ${actions.size}")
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
			TooltipTag.EDITOR_CODE_ACTIONS_KT_NULL_SAFETY_FIX_DIALOG,
		)
	}
}

private val NullSafetyKind.titleRes: Int
	get() =
		when (this) {
			NullSafetyKind.ASSERT_NON_NULL -> R.string.action_null_safety_assert
			NullSafetyKind.SAFE_CALL -> R.string.action_null_safety_safe_call
			NullSafetyKind.ELVIS -> R.string.action_null_safety_elvis
		}
