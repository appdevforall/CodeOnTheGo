package org.appdevforall.codeonthego.lsp.kotlin.actions

import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolKind
import org.appdevforall.codeonthego.indexing.jvm.JvmVisibility
import org.appdevforall.codeonthego.indexing.jvm.dedupeKey
import org.appdevforall.codeonthego.lsp.kotlin.compiler.AbstractCompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.findSymbolBySimpleName
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPriority
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.isAnalysisCancellation
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.retryingOnPreemption
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.kotlin.utils.collectImportUsage
import org.appdevforall.codeonthego.lsp.kotlin.utils.findNullableMemberAccess
import org.appdevforall.codeonthego.lsp.kotlin.utils.insertImport
import org.appdevforall.codeonthego.lsp.kotlin.utils.membersToImplement
import org.appdevforall.codeonthego.lsp.kotlin.utils.nullSafetyVariants
import org.appdevforall.codeonthego.lsp.kotlin.utils.organizedImportBlock
import org.appdevforall.codeonthego.lsp.kotlin.utils.renderOverrideStub
import org.appdevforall.codeonthego.lsp.kotlin.utils.toRange
import org.appdevforall.codeonthego.lsp.models.TextEdit
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.jetbrains.kotlin.analysis.api.symbols.KaClassKind
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolModality
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.slf4j.LoggerFactory
import java.nio.file.Path

private val logger = LoggerFactory.getLogger("KotlinActionCompute")

/**
 * Resolves [referenceName] to the importable classifiers known to [env], each mapped to the edits
 * that import it into the file at [nioPath]. Keyed by fully-qualified name, which is what
 * AddImportAction.postExec shows in the chooser -- so two index entries for the same class collapse into one
 * entry instead of duplicating it.
 *
 * Blocking: the index query is SQLite-backed and pinning the file resolves that file before handing
 * it over, so callers must stay off the main thread (the action's execAction wraps it in Dispatchers.IO).
 */
internal fun computeImportCandidates(
	env: AbstractCompilationEnvironment,
	nioPath: Path,
	referenceName: String,
): ImportCandidates {
	/*
	 * Resolved before the file is pinned, not inside the pin: this is a SQLite read that never
	 * reads the file, and a pin held across it freezes live-PSI refresh for the path - every
	 * concurrent acquirer joins the frozen instance and the refresh is only owed on release.
	 * Materialized here too, so the index's lazy source-active filter cannot trail into the scope.
	 *
	 * Left unbounded deliberately: dropping a candidate here would hide an importable class from
	 * the chooser. It stays cheap because it is an exact-name lookup on an indexed column narrowed
	 * to classifier kinds, so the row count is the number of classes with that simple name, not a
	 * scan. The kind restriction also keeps Kotlin from being offered a file facade, which is not
	 * a classifier.
	 *
	 * The same class indexed from two JARs on the active source set is two rows here, possibly
	 * with different visibility, so they are deduplicated below only after the visibility filter:
	 * deduplicating first could keep a hidden copy and drop the importable one.
	 */
	val classifiers =
		env.ktSymbolIndex
			.findSymbolBySimpleName(referenceName, limit = 0, kinds = JvmSymbolKind.CLASSIFIER_KINDS)
			.toList()

	if (classifiers.isEmpty()) {
		return ImportCandidates.Found(emptyMap())
	}

	return env.ktSymbolIndex.withLiveKtFile(nioPath) { live ->
		if (live.isStale) {
			// Joining another feature's scope hands over text older than the buffer, so the import
			// insertion point computed from it would land in the wrong place.
			logger.debug("skipping import candidates for {}: pinned text is behind the buffer", nioPath)
			return@withLiveKtFile ImportCandidates.FileChanged
		}

		val candidates =
			live.read { ktFile ->
				val currentPackage = ktFile.packageFqName.asString().ifEmpty { null }
				classifiers
					.filter { it.isImportableFrom(currentPackage) }
					.distinctBy { it.dedupeKey }
					.associate { it.fqName to insertImport(ktFile, it.fqName) }
			}

		if (live.isStale) {
			// Resolving the file and taking the read lock can both block long enough for the user to
			// type, and nothing between here and performCodeAction re-checks the insertion point.
			logger.debug("dropping import candidates for {}: buffer moved while computing", nioPath)
			return@withLiveKtFile ImportCandidates.FileChanged
		}

		ImportCandidates.Found(candidates)
	} ?: ImportCandidates.Found(emptyMap())
}

/**
 * Whether [this] classifier is one a file in [currentPackage] could actually import.
 *
 * A private declaration is never importable, and a package-private one only from its own package.
 * Public, protected, and internal candidates pass through unchanged: telling them apart needs the
 * use-site module that completion's visibility checker resolves, which is not available here, so
 * this only covers the visibility distinctions that a package name settles on its own.
 */
private fun JvmSymbol.isImportableFrom(currentPackage: String?): Boolean =
	when (visibility) {
		JvmVisibility.PRIVATE -> false
		JvmVisibility.PACKAGE_PRIVATE -> packageName == currentPackage
		JvmVisibility.PUBLIC, JvmVisibility.PROTECTED, JvmVisibility.INTERNAL -> true
	}

/**
 * The null-safety rewrites for the nullable member access spanning [startOffset] to [endOffset].
 *
 * Blocking: pinning the file resolves it first, so callers must stay off the main thread
 * (the action's execAction wraps it in Dispatchers.IO). Returns an empty list when the span names no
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

/**
 * Computes the text edits that organize the imports of the file at [nioPath] within [env].
 *
 * Returns an empty list when there is nothing to do (no imports, already organized, or no usable
 * range) *and* whenever anything in this pipeline (acquisition, analysis, or PSI access) throws: the
 * action framework only catches [IllegalArgumentException] and this runs on a coroutine scope with no
 * exception handler, so an uncaught throw here would crash the app. Degrading to zero edits is
 * always safe -- it just leaves the imports as-is, never produces a partial/incorrect rewrite.
 */
internal fun computeOrganizeEdit(
	env: AbstractCompilationEnvironment,
	nioPath: Path,
	cancelChecker: ICancelChecker,
): List<TextEdit> =
	runCatching {
		/*
		 * A user-invoked command: AnalysisPriority.COMMAND, retried once if keystroke-driven work
		 * preempts it (ADR 0011). Without the retry a preemption fell into the getOrElse below and
		 * organize-imports silently did nothing. The file is re-pinned per attempt because the
		 * preemptor also refreshed the live PSI.
		 */
		retryingOnPreemption(cancelChecker, "Organize imports for $nioPath") { checker ->
			env.ktSymbolIndex.withLiveKtFile(nioPath) { live ->
				if (live.isStale) {
					// Joining another feature's scope hands over text older than the buffer, and the
					// import-list range computed from it would replace the wrong span.
					logger.debug("skipping organize-imports for {}: pinned text is behind the buffer", nioPath)
					return@withLiveKtFile emptyList()
				}

				val edits =
					live.read { ktFile ->
						if (ktFile.importDirectives.isEmpty()) return@read emptyList()
						val usage = live.analyzing(AnalysisPriority.COMMAND, checker) { collectImportUsage(it) }
						val newText = organizedImportBlock(ktFile, usage) ?: return@read emptyList()
						val range = ktFile.importList?.textRange?.toRange(ktFile) ?: return@read emptyList()
						if (range == Range.NONE) return@read emptyList()
						listOf(TextEdit(range, newText))
					}

				if (live.isStale) {
					// The analysis above is slow enough for the user to type through, and nothing between
					// here and performCodeAction re-checks the range these edits were measured against.
					logger.debug("dropping organize-imports edits for {}: buffer moved while computing", nioPath)
					return@withLiveKtFile emptyList()
				}

				edits
			} ?: emptyList()
		}
	}.getOrElse { e ->
		if (e.isAnalysisCancellation()) {
			// Cancelled, or preempted past the retry above: not a failure, and warn-logging it would
			// bury the ones that are.
			logger.debug("Organize imports for {} was cancelled", nioPath, e)
		} else {
			logger.warn("Failed to organize imports", e)
		}
		emptyList()
	}

/**
 * Computes the edit that inserts stubs for the abstract members left unimplemented by the class or
 * object enclosing [offset] in the file at [nioPath].
 *
 * Returns an empty list when there is nothing to do (cursor not in a class/object, the declaration
 * is abstract/an interface/enum, or every required member is already implemented) *and* whenever
 * anything in this pipeline throws: the action framework only catches [IllegalArgumentException] and
 * this runs on a scope with no exception handler, so an uncaught throw here would crash the app.
 * Degrading to zero edits is always safe -- it inserts nothing rather than a partial rewrite.
 */
internal fun computeImplementMembersEdit(
	env: AbstractCompilationEnvironment,
	nioPath: Path,
	offset: Int,
	cancelChecker: ICancelChecker,
): List<TextEdit> =
	runCatching {
		/*
		 * A user-invoked command: AnalysisPriority.COMMAND, retried once if keystroke-driven work
		 * preempts it (ADR 0011). Without the retry a preemption fell into the getOrElse below and the
		 * action silently inserted nothing. The file is re-pinned per attempt because the preemptor
		 * also refreshed the live PSI.
		 */
		retryingOnPreemption(cancelChecker, "Implement members for $nioPath") { checker ->
			env.ktSymbolIndex.withLiveKtFile(nioPath) { live ->
				if (live.isStale) {
					// Joining another feature's scope hands over text older than the buffer, so both the
					// caret offset and the computed insertion point would land in the wrong place.
					logger.debug("skipping implement-members for {}: pinned text is behind the buffer", nioPath)
					return@withLiveKtFile emptyList()
				}

				val edits =
					live.read { ktFile ->
						val classOrObject = findEnclosingClassOrObject(ktFile, offset) ?: return@read emptyList()
						live.analyzing(AnalysisPriority.COMMAND, checker) {
							val classSymbol = classOrObject.symbol as? KaClassSymbol ?: return@analyzing emptyList()
							if (!isImplementable(classSymbol)) return@analyzing emptyList()

							val classIndent = classIndentOf(ktFile, classOrObject)
							val unit = detectIndentUnit(ktFile.text)
							val memberIndent = memberIndentOf(ktFile, classOrObject, classIndent, unit)
							val stubs = membersToImplement(classSymbol).mapNotNull { renderOverrideStub(it, memberIndent, unit) }
							if (stubs.isEmpty()) return@analyzing emptyList()

							buildInsertionEdit(ktFile, classOrObject, stubs, classIndent)
						}
					}

				if (live.isStale) {
					// The analysis above is slow enough for the user to type through, and nothing between
					// here and performCodeAction re-checks the offsets these edits were measured against.
					logger.debug("dropping implement-members edits for {}: buffer moved while computing", nioPath)
					return@withLiveKtFile emptyList()
				}

				edits
			} ?: emptyList()
		}
	}.getOrElse { e ->
		if (e.isAnalysisCancellation()) {
			// Cancelled, or preempted past the retry above: not a failure, and warn-logging it would
			// bury the ones that are.
			logger.debug("Implement-members edit for {} was cancelled", nioPath, e)
		} else {
			logger.warn("Failed to compute implement-members edit", e)
		}
		emptyList()
	}

/** Innermost [KtClassOrObject] containing [offset], or null. Tries [offset] then [offset]-1 so a caret sitting just after a token still resolves. */
private fun findEnclosingClassOrObject(
	ktFile: KtFile,
	offset: Int,
): KtClassOrObject? {
	val element = ktFile.findElementAt(offset) ?: ktFile.findElementAt((offset - 1).coerceAtLeast(0))
	return element?.let { PsiTreeUtil.getParentOfType(it, KtClassOrObject::class.java, false) }
}

/** Only concrete classes and objects are *required* to implement inherited members; abstract/sealed classes, interfaces, enums and annotations are not. */
private fun isImplementable(classSymbol: KaClassSymbol): Boolean {
	if (classSymbol.modality == KaSymbolModality.ABSTRACT || classSymbol.modality == KaSymbolModality.SEALED) return false
	return classSymbol.classKind == KaClassKind.CLASS || classSymbol.classKind.isObject
}

/** Leading whitespace of the line the declaration starts on (its base indentation). */
private fun classIndentOf(
	ktFile: KtFile,
	classOrObject: KtClassOrObject,
): String = leadingIndentAt(ktFile.text, classOrObject.textRange.startOffset)

/** The indentation each generated member should carry, matched to the surrounding code. */
private fun memberIndentOf(
	ktFile: KtFile,
	classOrObject: KtClassOrObject,
	classIndent: String,
	unit: String,
): String {
	// Prefer an existing member's exact indentation so stubs line up with hand-written code.
	val firstDecl = classOrObject.body?.declarations?.firstOrNull()
	if (firstDecl != null) return leadingIndentAt(ktFile.text, firstDecl.textRange.startOffset)
	return classIndent + unit
}

/** Leading run of spaces/tabs on the line containing [offset]. */
private fun leadingIndentAt(
	text: String,
	offset: Int,
): String {
	val lineStart = text.lastIndexOf('\n', offset - 1) + 1
	return text.substring(lineStart, offset).takeWhile { it == ' ' || it == '\t' }
}

/**
 * One indentation level for [text], inferred from its existing lines: a tab if any line is
 * tab-indented, otherwise the smallest positive run of leading spaces, defaulting to a single tab
 * when nothing is indented (the project convention). This keeps generated stubs consistent with the
 * file's own style rather than assuming tabs -- TextEdits bypass the editor's reindent, so the text
 * must be final.
 */
private fun detectIndentUnit(text: String): String {
	var minSpaces = Int.MAX_VALUE
	for (line in text.splitToSequence('\n')) {
		if (line.isEmpty() || line[0] == '\t') {
			if (line.isNotEmpty()) return "\t"
			continue
		}
		if (line[0] != ' ') continue
		val spaces = line.takeWhile { it == ' ' }.length
		if (spaces in 1 until minSpaces) minSpaces = spaces
	}
	return if (minSpaces == Int.MAX_VALUE) "\t" else " ".repeat(minSpaces)
}

/**
 * A single [TextEdit] that drops [stubs] into [classOrObject]'s body:
 * - no body -> append ` { ... }` after the declaration;
 * - empty body -> replace the whitespace between the braces;
 * - non-empty body -> insert after the last existing member (leaving existing code untouched).
 */
private fun buildInsertionEdit(
	ktFile: KtFile,
	classOrObject: KtClassOrObject,
	stubs: List<String>,
	classIndent: String,
): List<TextEdit> {
	val memberBlock = stubs.joinToString("\n\n")
	val body = classOrObject.body

	val edit =
		when {
			body == null -> {
				val at = classOrObject.textRange.endOffset
				TextEdit(TextRange(at, at).toRange(ktFile), " {\n$memberBlock\n$classIndent}")
			}

			body.declarations.isNotEmpty() -> {
				val at =
					body.declarations
						.last()
						.textRange.endOffset
				TextEdit(TextRange(at, at).toRange(ktFile), "\n\n$memberBlock")
			}

			else -> {
				val l = body.lBrace?.textRange?.endOffset ?: return emptyList()
				val r = body.rBrace?.textRange?.startOffset ?: return emptyList()
				TextEdit(TextRange(l, r).toRange(ktFile), "\n$memberBlock\n$classIndent")
			}
		}

	return if (edit.range == Range.NONE) emptyList() else listOf(edit)
}
