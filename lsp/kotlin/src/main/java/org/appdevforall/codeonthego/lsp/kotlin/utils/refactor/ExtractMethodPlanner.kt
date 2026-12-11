package org.appdevforall.codeonthego.lsp.kotlin.utils.refactor

import org.appdevforall.codeonthego.lsp.kotlin.compiler.AbstractCompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPriority
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.retryingOnPreemption
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.coroutines.cancellation.CancellationException

private val logger = LoggerFactory.getLogger("ExtractMethodPlanner")

/**
 * Computes the whole [ExtractMethodPlan] in one background analysis pass.
 *
 * Anything thrown in this pipeline degrades to a refusal plus a log line: the action framework
 * catches only `IllegalArgumentException` and this runs on a scope with no exception handler, so an
 * uncaught throw would crash the app. Cancellation is the exception -- it is re-thrown, since a
 * cancelled action has no result to report and the coroutine machinery already handles it.
 *
 * Everything that is not "your selection is not one region" refuses with [ExtractionRefusal.CouldNotAnalyse]:
 * blaming a selection that may have been fine is worse than saying nothing useful.
 */
internal fun buildExtractMethodPlan(
	env: AbstractCompilationEnvironment,
	nioPath: Path,
	selectionStart: Int,
	selectionEnd: Int,
	documentVersion: Int?,
	cancelChecker: ICancelChecker,
): ExtractMethodPlan =
	runCatching {
		/*
		 * Another path's edit raises the analysis barrier for every priority, which preempts this
		 * user-invoked plan; it is retried once, re-pinning the file, rather than failing the action.
		 */
		retryingOnPreemption(cancelChecker, "Extract-method plan for $nioPath") { checker ->
			env.ktSymbolIndex.withLiveKtFile(nioPath) { live ->
				if (live.isStale) {
					/*
					 * Joining another feature's scope hands over its text, which can be older than the buffer.
					 * The caller stamps `documentVersion` from the live buffer, so the apply-time version guard
					 * would compare an honest stamp against text one edit behind and pass - and offsets computed
					 * here would replace the wrong span. Refusing is the only safe answer.
					 */
					logger.debug("refusing extract-method plan for {}: pinned text is behind the buffer", nioPath)
					return@withLiveKtFile ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)
				}

				live.read { ktFile ->
					val fileText = ktFile.text
					val region =
						resolveExtractionRegion(ktFile, selectionStart, selectionEnd)
							?: return@read ExtractMethodPlan.refused(ExtractionRefusal.NotASingleRegion, fileText, documentVersion)

					live.analyzing(AnalysisPriority.INTERACTIVE, checker) {
						val results =
							when (region) {
								is ExtractionRegion.Expressions -> {
									region.candidates.map { buildCandidate(listOf(it), isExpression = true, fileText = fileText) }
								}

								is ExtractionRegion.Statements -> {
									listOf(buildCandidate(region.statements, isExpression = false, fileText = fileText))
								}
							}

						val candidates = results.filterIsInstance<SignatureResult.Success>().map { it.candidate }
						if (candidates.isEmpty()) {
							/*
							 * The innermost region is the one the user pointed at, so its reason is the one to show.
							 * A region with no reason at all cannot happen; if it does, saying nothing useful beats
							 * blaming the selection.
							 */
							val refusal =
								results.filterIsInstance<SignatureResult.Refused>().firstOrNull()?.refusal
									?: ExtractionRefusal.CouldNotAnalyse
							return@analyzing ExtractMethodPlan.refused(refusal, fileText, documentVersion)
						}

						ExtractMethodPlan(
							fileText = fileText,
							documentVersion = documentVersion,
							candidates = candidates,
							refusal = null,
						)
					}
				}
			} ?: ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)
		}
	}.getOrElse { error ->
		if (error is CancellationException) throw error
		logger.warn("Failed to build extract-method plan for {}", nioPath, error)
		ExtractMethodPlan.refused(ExtractionRefusal.CouldNotAnalyse)
	}
