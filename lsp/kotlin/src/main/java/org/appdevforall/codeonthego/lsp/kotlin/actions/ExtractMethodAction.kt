package org.appdevforall.codeonthego.lsp.kotlin.actions

import android.content.Context
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.get
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.actions.requireEditor
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer
import org.appdevforall.codeonthego.lsp.kotlin.refactor.KOTLIN_NAME_MESSAGES
import org.appdevforall.codeonthego.lsp.kotlin.refactor.candidateFor
import org.appdevforall.codeonthego.lsp.kotlin.refactor.toMethodCandidateViews
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractMethodCandidate
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionRefusal
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.ExtractionRefusal.ReassignsOuterVar.Cause
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.HARD_KEYWORDS
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.buildExtractMethodPlan
import org.appdevforall.codeonthego.lsp.kotlin.utils.refactor.buildExtractMethodRewrites
import org.appdevforall.codeonthego.lsp.models.CodeActionItem
import org.appdevforall.codeonthego.lsp.models.CodeActionKind
import org.appdevforall.codeonthego.lsp.models.Command
import org.appdevforall.codeonthego.lsp.models.DocumentChange
import org.appdevforall.codeonthego.lsp.refactor.toTextEdit
import org.appdevforall.codeonthego.lsp.ui.ExtractMethodSelection
import org.appdevforall.codeonthego.lsp.ui.ExtractMethodSheet
import org.appdevforall.codeonthego.lsp.ui.findFragmentActivity
import org.appdevforall.codeonthego.projects.FileManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.tasks.createJobCancelChecker
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfo
import java.nio.file.Path

/**
 * Moves the expression at the cursor, or a selected range of statements, into a new `private fun`.
 *
 * [execAction] runs one background analysis pass and returns a plain-data [ExtractMethodPlan];
 * [postExec] shows the sheet and turns the user's choice into two text edits with pure offset
 * arithmetic. Where the region cannot be moved faithfully the plan carries a typed refusal, which
 * postExec renders as a specific message rather than a generic failure (ADR 0014).
 */
class ExtractMethodAction : BaseKotlinCodeAction() {
	companion object {
		const val ID = "ide.editor.lsp.kt.extractMethod"
	}

	override var titleTextRes: Int = R.string.action_extract_method
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_KT_EXTRACT_METHOD

	override val id: String = ID
	override var label: String = ""

	// Analysis must not run on the UI thread, so the selection is read at the top of execAction on a
	// background thread. A torn read while the user is mid-edit can only produce a plan the
	// document-version guard then refuses to apply.
	override var requiresUIThread: Boolean = false

	// Intentionally no prepare() visibility gate: deciding whether anything is extractable needs a K2
	// analysis session, far too costly for prepare(). The action stays visible on any Kotlin file and
	// reports a refusal instead.

	override suspend fun execAction(data: ActionData): ExtractMethodPlan {
		val server =
			data.get<KotlinLanguageServer>()
				?: return ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)
		val nioPath = data.requireFile().toPath()
		val env =
			server.compilationEnvironmentFor(nioPath)
				?: return ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)

		val cursor = data.requireEditor().cursor
		return buildExtractMethodPlan(
			env = env,
			nioPath = nioPath,
			selectionStart = minOf(cursor.left, cursor.right),
			selectionEnd = maxOf(cursor.left, cursor.right),
			documentVersion = documentVersionOf(nioPath),
			// Ties the analysis to this action's coroutine: cancelling the action aborts the analysis.
			cancelChecker = createJobCancelChecker(),
		)
	}

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		super.postExec(data, result)
		if (result !is ExtractMethodPlan) return

		val context = data.requireContext()
		if (result.isEmpty) {
			flashInfo(refusalMessage(context, result.refusal ?: ExtractionRefusal.CouldNotAnalyse))
			return
		}

		val activity =
			context.findFragmentActivity()
				?: run {
					// A wiring problem rather than a user path: the editor is always hosted by one.
					logger.warn("No FragmentActivity for the editor context. Cannot show the extract sheet.")
					flashError(R.string.msg_cannot_perform_fix)
					return
				}

		val shown =
			ExtractMethodSheet.show(
				activity,
				result.toMethodCandidateViews(),
				HARD_KEYWORDS,
				KOTLIN_NAME_MESSAGES,
			) { selection -> applySelection(data, result, selection) }
		if (!shown) {
			logger.warn("Fragment manager unavailable. Cannot show the extract sheet.")
		}
	}

	/**
	 * Turns the user's choice into the two edits and hands them to the language client.
	 *
	 * The document version is re-read here rather than trusted from the plan: the editor stays
	 * reachable while the sheet is open, and applying spans computed against older text would corrupt
	 * the file. Refusing is always safe; the user can invoke the action again.
	 *
	 * Runs from the sheet's click handler, outside `execAction` and so outside every guard the action
	 * framework provides -- nothing here may throw (R16), hence the [runCatching].
	 */
	private fun applySelection(
		data: ActionData,
		plan: ExtractMethodPlan,
		selection: ExtractMethodSelection,
	) {
		runCatching { performSelection(data, plan, selection) }.onFailure { error ->
			logger.error("Failed to apply the extract-method selection '{}'", selection.name, error)
			flashError(R.string.msg_cannot_perform_fix)
		}
	}

	private fun performSelection(
		data: ActionData,
		plan: ExtractMethodPlan,
		selection: ExtractMethodSelection,
	) {
		val file = data.requireFile()
		val nioPath = file.toPath()
		if (plan.documentVersion == null || documentVersionOf(nioPath) != plan.documentVersion) {
			flashInfo(R.string.msg_extract_method_file_changed)
			return
		}

		val candidate: ExtractMethodCandidate =
			plan.candidateFor(selection) ?: run {
				logger.warn("Selection {} does not address the plan it came from.", selection)
				flashError(R.string.msg_cannot_perform_fix)
				return
			}

		val rewrites =
			buildExtractMethodRewrites(plan.fileText, candidate, selection.name) ?: run {
				logger.warn("Could not build an extract-method rewrite for '{}'", candidate.label)
				flashError(R.string.msg_cannot_perform_fix)
				return
			}

		val client =
			data.languageClient ?: run {
				logger.warn("No language client set. Cannot extract method.")
				return
			}

		client.performCodeAction(
			CodeActionItem(
				title = label,
				changes =
					listOf(
						DocumentChange(
							file = nioPath,
							// Already in descending document order: applyActionEdits applies these in list
							// order with line/column ranges, so the call site must not shift the insertion point.
							edits = rewrites.map { it.toTextEdit(plan.fileText) },
						),
					),
				kind = CodeActionKind.QuickFix,
				// The rewrites are emitted fully indented; CMD_FORMAT_CODE is a no-op for Kotlin anyway.
				command = Command("", ""),
			),
		)
	}

	/**
	 * Each refusal names the construct in the way; a generic message reads as a broken feature.
	 *
	 * Exhaustive with no `else`: a future variant added without a message here is a compile error
	 * rather than a silent gap.
	 */
	private fun refusalMessage(
		context: Context,
		refusal: ExtractionRefusal,
	): String =
		when (refusal) {
			ExtractionRefusal.NotASingleRegion -> {
				context.getString(R.string.msg_extract_method_not_single_region)
			}

			ExtractionRefusal.CouldNotAnalyse -> {
				context.getString(R.string.msg_extract_method_could_not_analyse)
			}

			is ExtractionRefusal.MultipleOutputs -> {
				context.getString(R.string.msg_extract_method_multiple_outputs, refusal.names.joinToString(", "))
			}

			is ExtractionRefusal.OutputNotReturnable -> {
				context.getString(R.string.msg_extract_method_output_not_returnable, refusal.name)
			}

			is ExtractionRefusal.ReassignsOuterVar -> {
				val message =
					when (refusal.cause) {
						Cause.VALUE_USED -> R.string.msg_extract_method_reassigns_outer_var_value_used
						Cause.SHARED_WITH_CLOSURE -> R.string.msg_extract_method_reassigns_outer_var_closure
						Cause.INSIDE_TRY -> R.string.msg_extract_method_reassigns_outer_var_try
						Cause.INSIDE_CATCHING_CALL -> R.string.msg_extract_method_reassigns_outer_var_catching_call
						Cause.SMART_CAST -> R.string.msg_extract_method_reassigns_outer_var_smart_cast
						Cause.OTHER -> R.string.msg_extract_method_reassigns_outer_var
					}
				context.getString(message, refusal.name)
			}

			ExtractionRefusal.ExitsRegion -> {
				context.getString(R.string.msg_extract_method_exits_region)
			}

			ExtractionRefusal.AnonymousExtensionFunction -> {
				context.getString(R.string.msg_extract_method_anonymous_extension_function)
			}

			ExtractionRefusal.PublicInlineFunction -> {
				context.getString(R.string.msg_extract_method_public_inline_function)
			}

			is ExtractionRefusal.InnerImplicitReceiver -> {
				context.getString(R.string.msg_extract_method_inner_implicit_receiver, refusal.construct)
			}

			is ExtractionRefusal.UsesTypeParameter -> {
				context.getString(R.string.msg_extract_method_uses_type_parameter, refusal.name)
			}

			ExtractionRefusal.UnrenderableType -> {
				context.getString(R.string.msg_extract_method_unrenderable_type)
			}

			ExtractionRefusal.UsesBackingField -> {
				context.getString(R.string.msg_extract_method_uses_backing_field)
			}

			is ExtractionRefusal.SmartCastParameter -> {
				context.getString(R.string.msg_extract_method_smart_cast_parameter, refusal.name)
			}

			is ExtractionRefusal.CapturedLocalDeclaration -> {
				context.getString(R.string.msg_extract_method_captured_local_declaration, refusal.name)
			}

			is ExtractionRefusal.InlinedLambdaParameter -> {
				context.getString(R.string.msg_extract_method_inlined_lambda_parameter, refusal.name)
			}

			is ExtractionRefusal.SmartCastLost -> {
				context.getString(R.string.msg_extract_method_smart_cast_lost, refusal.name)
			}
		}

	/** Null when the document is not open, which the guard reads as "unverifiable" and refuses. */
	private fun documentVersionOf(path: Path): Int? = FileManager.getActiveDocument(path)?.version
}
