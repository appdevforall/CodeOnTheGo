package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import io.sentry.Attachment
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import org.appdevforall.codeonthego.indexing.jvm.JvmClassInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmFieldInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmFunctionInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmParameterInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmSourceLanguage
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolKind
import org.appdevforall.codeonthego.indexing.jvm.JvmTypeAliasInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmVisibility
import org.appdevforall.codeonthego.indexing.jvm.KotlinClassInfo
import org.appdevforall.codeonthego.indexing.jvm.KotlinFunctionInfo
import org.appdevforall.codeonthego.indexing.jvm.KotlinPropertyInfo
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadata
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.jvm.jvmCallableKey
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPriority
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.ScheduledCancelChecker
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.UnpinnedAnalysis
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.analyzeMaybeDangling
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.backingFilePath
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.utils.toNioPathOrNull
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.appdevforall.codeonthego.projects.FileManager
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaNamedFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaPropertySymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.symbols.typeParameters
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.debugText.getDebugText
import org.jetbrains.kotlin.utils.exceptions.KotlinExceptionWithAttachments
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.pathString

private val logger =
	LoggerFactory.getLogger(
		"org.appdevforall.codeonthego.lsp.kotlin.compiler.index.SourceFileIndexer",
	)

/**
 * True when this throwable (or any cause) is a missing-file failure. Usually a dependency: FIR
 * resolution tried to read a jar that no longer exists on disk - typically a Gradle transform-cache
 * entry evicted or rebuilt while indexing was in flight (ADFA-4755). Expected and transient, so we skip
 * error reporting for it; a later index pass, once the build settles, succeeds. The FIR layer wraps the
 * original [NoSuchFileException] in KotlinIllegalArgumentExceptionWithAttachments / RuntimeException,
 * so we scan the whole cause chain. Bounded to guard against a self-referential cause.
 * [toMetadataOrNull] uses it for a source file that is gone.
 */
internal fun Throwable.isMissingClasspathFile(): Boolean =
	generateSequence(this) { it.cause }
		.take(32)
		.any { it is NoSuchFileException || it is FileNotFoundException }

/**
 * Whether a failure in this pass is a side effect of closing the project rather than a fault to report.
 *
 * Closing cancels every pass, waits a bounded time, then disposes the project under any pass still
 * running, which fails on whatever service went first (ADFA-5658). Disposal tears services down before
 * [Project.isDisposed] turns true, so the earlier cancellation is checked too. An edit also cancels the
 * pass it supersedes; a real fault then shows up in the pass that replaces it.
 */
private fun isPassAbandoned(
	project: Project,
	cancelChecker: ICancelChecker,
): Boolean = project.isDisposed || cancelChecker.isCancelled()

/**
 * This resolver's answer, or null when it throws: e.g. the path's last refresh failed, so its future
 * completed exceptionally. Callers run outside any catch on a scope with no exception handler.
 */
private fun ((Path, KtFile) -> Boolean).orNull(
	path: Path,
	ktFile: KtFile,
): Boolean? =
	try {
		invoke(path, ktFile)
	} catch (e: CancellationException) {
		throw e
	} catch (e: Throwable) {
		logger.warn("Could not tell which instance FIR resolves {} to", path, e)
		null
	}

internal fun KtFile.toMetadata(
	project: Project,
	isIndexed: Boolean = false,
): KtFileMetadata =
	project.read {
		KtFileMetadata(
			filePath =
				checkNotNull((virtualFile?.toNioPathOrNull() ?: backingFilePath)) {
					"KtFile '$name' has neither a resolvable virtualFile path nor a backingFilePath"
				}.pathString,
			packageFqName = packageFqName.asString(),
			lastModified =
				(backingFilePath?.let { FileManager.getLastModified(it) })
					?: Instant.ofEpochMilli(virtualFile?.timeStamp ?: System.currentTimeMillis()),
			modificationStamp = modificationStamp,
			isIndexed = isIndexed,
			symbolKeys = emptyList(),
		)
	}

/**
 * This file's metadata, or null when it cannot be read, e.g. a build or the user deleted the file after
 * it was queued (ADFA-7179). Callers run on a scope with no exception handler, so a throw would close the app.
 */
internal fun KtFile.toMetadataOrNull(
	project: Project,
	isIndexed: Boolean,
): KtFileMetadata? =
	try {
		toMetadata(project, isIndexed)
	} catch (e: CancellationException) {
		throw e
	} catch (e: Throwable) {
		if (e.isMissingClasspathFile()) {
			logger.debug("Skipping {}: the file is gone", name, e)
		} else {
			logger.error("Failed to read metadata of {}", name, e)
			Sentry.captureException(e)
		}
		null
	}

/**
 * Indexes [ktFile]'s declarations into [symbolsIndex] and records it in [fileIndex].
 *
 * Returns true only when it wrote the file's symbols; false when the file was unchanged, could not
 * be analyzed, is not the instance FIR resolves its path to, or an index was closed.
 *
 * [resolvesTo] tells whether FIR resolves a path to a given instance. It must not block or refresh.
 */
@OptIn(UnpinnedAnalysis::class)
internal suspend fun indexSourceFile(
	project: Project,
	ktFile: KtFile,
	fileIndex: KtFileMetadataIndex,
	symbolsIndex: JvmSymbolIndex,
	cancelChecker: ICancelChecker,
	resolvesTo: (Path, KtFile) -> Boolean,
): Boolean {
	// Indexing runs at the lowest priority, yielding to completion and diagnostics. Wrapping the checker
	// lets the scheduler preempt an in-progress pass; the preemption surfaces as AnalysisPreemptedException
	// at the abortIfCancelled() checkpoints below, which IndexWorker catches to re-queue the file.
	val checker = cancelChecker as? ScheduledCancelChecker ?: ScheduledCancelChecker(cancelChecker)

	// Defensive backstop: this runs on the debounced/async index scope, so a disposal path that
	// didn't first drain & join the workers could otherwise touch PSI on a disposed project and
	// throw "Project is already disposed" (APPDEVFORALL-17R). Cheap fast-path before the reads below.
	if (project.isDisposed) return false

	// Re-check disposal *inside* the read lock so it is atomic with toMetadata()'s PSI access:
	// the fast-path check above can race a concurrent disposal before toMetadata enters its read.
	val newFile =
		project.read {
			if (project.isDisposed) return@read null
			val metadata = ktFile.toMetadataOrNull(project, isIndexed = true) ?: return@read null
			/*
			 * FIR resolves an open path to its newest parse, so analysing any other instance (the disk copy
			 * on a full pass, or an edit's superseded parse) finds no FIR for its declarations (ADFA-5763).
			 * Skip it: the refresh that produced the newer instance queued that instance's own pass.
			 */
			if (resolvesTo.orNull(Path.of(metadata.filePath), ktFile) != true) {
				logger.debug("Skipping {}: FIR resolves its path to another instance", metadata.filePath)
				return@read null
			}
			metadata
		} ?: return false
	val existingFile = fileIndex.get(newFile.filePath)
	checker.abortIfCancelled()

	if (KtFileMetadata.shouldBeSkipped(existingFile, newFile) && existingFile?.isIndexed == true) {
		return false
	}

	// Remove stale symbols written during the previous indexing pass.
	if (existingFile?.isIndexed == true) {
		symbolsIndex.removeBySource(newFile.filePath)
		checker.abortIfCancelled()
	}

	// Defense in depth: analyzeDeclaration already swallows per-declaration analysis failures, but a
	// failure during analyze() session setup (e.g. a Gradle transform-cache jar vanishing mid-index,
	// ADFA-4755) escapes here into KtSymbolIndex.scope, which has no CoroutineExceptionHandler - an
	// uncaught throw there crashes the app. Degrade to skipping this pass; the file retries next time.
	// The catch is intentionally broad (Throwable, matching this module's other analysis handlers):
	// because this scope has no exception handler, narrowing it would let Error-type failures (e.g. a
	// StackOverflowError from deep FIR recursion, a LinkageError from a stale analysis classpath) crash
	// the app instead of degrading. CancellationException is rethrown first to keep cancellation intact.
	val symbols =
		try {
			project.read {
				// Atomic w.r.t. the read lock: bail if the project was disposed before we acquired it.
				if (project.isDisposed) return@read emptyList()

				val list = mutableListOf<JvmSymbol>()
				analyzeMaybeDangling(ktFile, AnalysisPriority.INDEXING, checker) {
					val session = this
					ktFile.accept(
						object : KtTreeVisitorVoid() {
							override fun visitDeclaration(dcl: KtDeclaration) {
								checker.abortIfCancelled()
								val symbol =
									with(session) {
										analyzeDeclaration(newFile.filePath, dcl, resolvesTo) {
											isPassAbandoned(project, cancelChecker)
										}
									}
								checker.abortIfCancelled()
								symbol?.let { list.add(it) }
								super.visitDeclaration(dcl)
							}
						},
					)
				}
				list
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Throwable) {
			if (isPassAbandoned(project, cancelChecker)) {
				logger.debug("Index pass for {} failed after it was abandoned", newFile.filePath, e)
			} else if (e.isMissingClasspathFile()) {
				logger.debug("Skipping index pass for {}: dependency jar unavailable", newFile.filePath, e)
			} else {
				logger.error("Failed to index {}", newFile.filePath, e)
				Sentry.captureException(e)
			}
			return false
		}

	symbolsIndex.insertAll(symbols.asSequence())
	fileIndex.upsert(newFile.copy(symbolKeys = symbols.map { it.key }))
	// A closed index drops writes silently; closing is one-way, so checking afterwards never over-reports.
	return fileIndex.isOpen && symbolsIndex.isOpen
}

@OptIn(KaImplementationDetail::class)
private fun KaSession.analyzeDeclaration(
	filePath: String,
	dcl: KtDeclaration,
	resolvesTo: (Path, KtFile) -> Boolean,
	isAbandoned: () -> Boolean,
): JvmSymbol? {
	dcl.name ?: return null
	return runCatching {
		when (dcl) {
			is KtNamedFunction -> analyzeFunction(filePath, dcl)
			is KtClassOrObject -> analyzeClassOrObject(filePath, dcl)
			is KtParameter -> analyzeParameter(filePath, dcl)
			is KtProperty -> analyzeProperty(filePath, dcl)
			is KtTypeAlias -> analyzeTypeAlias(filePath, dcl)
			else -> null
		}
	}.onFailure { err ->
		// runCatching catches Throwable, so preserve cancellation instead of reporting it as a failure.
		if (err is CancellationException) throw err
		if (isAbandoned()) {
			logger.debug("Skipping symbol in {}: the pass was abandoned", filePath, err)
			return@onFailure
		}
		if (err.isMissingClasspathFile()) {
			logger.debug("Skipping symbol in {}: dependency jar unavailable during indexing", filePath, err)
			return@onFailure
		}
		Sentry.captureException(err) { scope ->
			scope.apply {
				setExtra("fpth", filePath)
				// False means the instance was superseded mid-pass; true means the failure has another cause.
				setTag("instanceMatches", resolvesTo.orNull(Path.of(filePath), dcl.containingKtFile)?.toString() ?: "unknown")
				setExtra("dcl", dcl.name)
				setExtra("dcl.dbg", dcl.getDebugText())
				setExtra(
					"par.dbg",
					(dcl.parent as? KtElement)?.getDebugText() ?: dcl.parent?.toString() ?: "none",
				)
				if (err is KotlinExceptionWithAttachments) {
					err.attachments.forEach { attachment ->
						scope.addAttachment(Attachment(attachment.bytes, attachment.path))
					}
				}
			}
		}
	}.getOrNull()
}

/**
 * Slash-package / dollar-nesting internal name for this class.
 * Returns null for anonymous/local classes that have no stable FQ name.
 */
private fun KtClassOrObject.internalName(): String? {
	val pkg = containingKtFile.packageFqName.asString()
	val fqName = fqName?.asString() ?: return null
	val relative = if (pkg.isEmpty()) fqName else fqName.removePrefix("$pkg.")
	return if (pkg.isEmpty()) {
		relative.replace('.', '$')
	} else {
		"${pkg.replace('.', '/')}/${relative.replace('.', '$')}"
	}
}

/**
 * Walk the PSI parent chain to find the internal name of the nearest
 * enclosing class or object.  Returns null for top-level declarations.
 */
private fun KtDeclaration.containingClassInternalName(): String? {
	var p = parent
	while (p != null) {
		if (p is KtClassOrObject) return p.internalName()
		p = p.parent
	}
	return null
}

private fun KtModifierListOwner.jvmVisibility(): JvmVisibility =
	when {
		hasModifier(KtTokens.PRIVATE_KEYWORD) -> JvmVisibility.PRIVATE
		hasModifier(KtTokens.PROTECTED_KEYWORD) -> JvmVisibility.PROTECTED
		hasModifier(KtTokens.INTERNAL_KEYWORD) -> JvmVisibility.INTERNAL
		else -> JvmVisibility.PUBLIC
	}

/**
 * Slash-package / dollar-nesting internal name for a resolved [KaType].
 * Mirrors [KotlinMetadataScanner]'s `kmTypeToName`.
 * Returns an empty string for unresolvable types (type parameters, errors).
 */
private fun KaSession.kaTypeInternalName(type: KaType): String {
	if (type !is KaClassType) return ""
	val classId = type.classId
	val pkg = classId.packageFqName.asString()
	val rel = classId.relativeClassName.asString()
	return if (pkg.isEmpty()) {
		rel.replace('.', '$')
	} else {
		"${pkg.replace('.', '/')}/${rel.replace('.', '$')}"
	}
}

/**
 * Short display name (last segment after '/' and '$'), with generic arguments
 * and a trailing '?' for nullable types.
 * Mirrors [KotlinMetadataScanner]'s `kmTypeToDisplayName`.
 */
private fun KaSession.kaTypeDisplayName(type: KaType): String {
	if (type !is KaClassType) return ""
	val base = kaTypeInternalName(type).substringAfterLast('/').substringAfterLast('$')
	val args = type.typeArguments.mapNotNull { it.type?.let { t -> kaTypeDisplayName(t) } }
	return buildString {
		append(base)
		if (args.isNotEmpty()) append("<${args.joinToString(", ")}>")
		if (type.isMarkedNullable) append("?")
	}
}

private fun KaSession.analyzeFunction(
	filePath: String,
	dcl: KtNamedFunction,
): JvmSymbol? {
	if (dcl.isLocal) return null
	val fnName = dcl.name ?: return null
	val visibility = dcl.jvmVisibility()
	if (visibility == JvmVisibility.PRIVATE) return null

	val pkg = dcl.containingKtFile.packageFqName.asString()
	val containingClass = dcl.containingClassInternalName()

	val fnSymbol = dcl.symbol as? KaNamedFunctionSymbol ?: return null

	val parameters =
		fnSymbol.valueParameters.map { param ->
			JvmParameterInfo(
				name = param.name.asString(),
				typeName = kaTypeInternalName(param.returnType),
				typeDisplayName = kaTypeDisplayName(param.returnType),
				hasDefaultValue = param.hasDefaultValue,
				isVararg = param.isVararg,
			)
		}

	val receiverType = fnSymbol.receiverParameter?.returnType
	val returnType = fnSymbol.returnType

	// Mirrors KotlinMetadataScanner.extractFunction key / name conventions.
	val qualifiedName =
		if (containingClass != null) {
			"$containingClass#$fnName"
		} else {
			"$pkg#$fnName"
		}
	val key =
		jvmCallableKey(qualifiedName, receiverType?.let { kaTypeInternalName(it) }, parameters.map { it.typeFqName })

	val signatureDisplay =
		buildString {
			append("(")
			append(parameters.joinToString(", ") { "${it.name}: ${it.typeDisplayName}" })
			append("): ")
			append(kaTypeDisplayName(returnType))
		}

	return JvmSymbol(
		key = key,
		sourceId = filePath,
		name = qualifiedName,
		shortName = fnName,
		packageName = pkg,
		kind = if (receiverType != null) JvmSymbolKind.EXTENSION_FUNCTION else JvmSymbolKind.FUNCTION,
		language = JvmSourceLanguage.KOTLIN,
		visibility = visibility,
		data =
			JvmFunctionInfo(
				containingClassName = containingClass ?: "",
				returnTypeName = kaTypeInternalName(returnType),
				returnTypeDisplayName = kaTypeDisplayName(returnType),
				parameterCount = parameters.size,
				parameters = parameters,
				signatureDisplay = signatureDisplay,
				typeParameters = fnSymbol.typeParameters.map { it.name.asString() },
				kotlin =
					KotlinFunctionInfo(
						receiverTypeName = receiverType?.let { kaTypeInternalName(it) } ?: "",
						receiverTypeDisplayName = receiverType?.let { kaTypeDisplayName(it) } ?: "",
						isSuspend = fnSymbol.isSuspend,
						isInline = fnSymbol.isInline,
						isInfix = fnSymbol.isInfix,
						isOperator = fnSymbol.isOperator,
						isTailrec = fnSymbol.isTailRec,
						isExternal = fnSymbol.isExternal,
						isExpect = fnSymbol.isExpect,
						isReturnTypeNullable = returnType.isMarkedNullable,
					),
			),
	)
}

@OptIn(KaExperimentalApi::class)
private fun KaSession.analyzeClassOrObject(
	filePath: String,
	dcl: KtClassOrObject,
): JvmSymbol? {
	dcl.name ?: return null // anonymous objects have no stable name
	val visibility = dcl.jvmVisibility()
	if (visibility == JvmVisibility.PRIVATE) return null

	val internalName = dcl.internalName() ?: return null
	val pkg = dcl.containingKtFile.packageFqName.asString()
	val shortName = internalName.substringAfterLast('/').substringAfterLast('$')
	val containingClass = dcl.containingClassInternalName()

	val clsSymbol = dcl.symbol as? KaClassSymbol ?: return null

	val kind =
		when (dcl) {
			is KtObjectDeclaration if dcl.isCompanion() -> JvmSymbolKind.COMPANION_OBJECT
			is KtObjectDeclaration -> JvmSymbolKind.OBJECT
			is KtClass if dcl.isInterface() -> JvmSymbolKind.INTERFACE
			is KtClass if dcl.isEnum() -> JvmSymbolKind.ENUM
			is KtClass if dcl.isAnnotation() -> JvmSymbolKind.ANNOTATION_CLASS
			is KtClass if dcl.isData() -> JvmSymbolKind.DATA_CLASS
			is KtClass if dcl.hasModifier(KtTokens.VALUE_KEYWORD) -> JvmSymbolKind.VALUE_CLASS
			is KtClass if dcl.hasModifier(KtTokens.SEALED_KEYWORD) -> JvmSymbolKind.SEALED_CLASS
			else -> JvmSymbolKind.CLASS
		}

	val supertypes =
		clsSymbol.superTypes.mapNotNull { st ->
			if (st !is KaClassType) return@mapNotNull null
			val sId = st.classId
			val sPkg = sId.packageFqName.asString()
			val sRel = sId.relativeClassName.asString()
			val sInternal =
				if (sPkg.isEmpty()) {
					sRel.replace('.', '$')
				} else {
					"${sPkg.replace('.', '/')}/${sRel.replace('.', '$')}"
				}
			if (sInternal == "kotlin/Any") null else sInternal
		}

	return JvmSymbol(
		key = internalName,
		sourceId = filePath,
		name = internalName,
		shortName = shortName,
		packageName = pkg,
		kind = kind,
		language = JvmSourceLanguage.KOTLIN,
		visibility = visibility,
		data =
			JvmClassInfo(
				internalName = internalName,
				containingClassName = containingClass ?: "",
				supertypeNames = supertypes,
				typeParameters = clsSymbol.typeParameters.map { it.name.asString() },
				isAbstract = dcl.hasModifier(KtTokens.ABSTRACT_KEYWORD),
				isFinal = dcl.hasModifier(KtTokens.FINAL_KEYWORD),
				isInner = dcl is KtClass && dcl.isInner(),
				isStatic = containingClass != null && !(dcl is KtClass && dcl.isInner()),
				kotlin =
					KotlinClassInfo(
						isData = dcl is KtClass && dcl.isData(),
						isValue = dcl is KtClass && dcl.hasModifier(KtTokens.VALUE_KEYWORD),
						isSealed = dcl is KtClass && dcl.hasModifier(KtTokens.SEALED_KEYWORD),
						isFunInterface = dcl is KtClass && dcl.hasModifier(KtTokens.FUN_KEYWORD),
						isExpect = dcl.hasModifier(KtTokens.EXPECT_KEYWORD),
						isActual = dcl.hasModifier(KtTokens.ACTUAL_KEYWORD),
						isExternal = dcl.hasModifier(KtTokens.EXTERNAL_KEYWORD),
					),
			),
	)
}

private fun KaSession.analyzeProperty(
	filePath: String,
	dcl: KtProperty,
): JvmSymbol? {
	if (dcl.isLocal) return null
	val propName = dcl.name ?: return null
	val visibility = dcl.jvmVisibility()
	if (visibility == JvmVisibility.PRIVATE) return null

	val pkg = dcl.containingKtFile.packageFqName.asString()
	val containingClass = dcl.containingClassInternalName()

	val propSymbol = dcl.symbol as? KaPropertySymbol ?: return null
	val returnType = propSymbol.returnType
	val receiverType = propSymbol.receiverParameter?.returnType

	val qualifiedName =
		if (containingClass != null) {
			"$containingClass#$propName"
		} else {
			"$pkg#$propName"
		}

	return JvmSymbol(
		key = jvmCallableKey(qualifiedName, receiverType?.let { kaTypeInternalName(it) }, parameterTypeNames = null),
		sourceId = filePath,
		name = qualifiedName,
		shortName = propName,
		packageName = pkg,
		kind = if (receiverType != null) JvmSymbolKind.EXTENSION_PROPERTY else JvmSymbolKind.PROPERTY,
		language = JvmSourceLanguage.KOTLIN,
		visibility = visibility,
		data =
			JvmFieldInfo(
				containingClassName = containingClass ?: "",
				typeName = kaTypeInternalName(returnType),
				typeDisplayName = kaTypeDisplayName(returnType),
				kotlin =
					KotlinPropertyInfo(
						receiverTypeName = receiverType?.let { kaTypeInternalName(it) } ?: "",
						receiverTypeDisplayName = receiverType?.let { kaTypeDisplayName(it) } ?: "",
						isConst = dcl.hasModifier(KtTokens.CONST_KEYWORD),
						isLateinit = dcl.hasModifier(KtTokens.LATEINIT_KEYWORD),
						hasGetter = dcl.getter != null,
						hasSetter = dcl.setter != null,
						isDelegated = dcl.delegateExpression != null,
						isTypeNullable = returnType.isMarkedNullable,
						isExpect = dcl.hasModifier(KtTokens.EXPECT_KEYWORD),
						isActual = dcl.hasModifier(KtTokens.ACTUAL_KEYWORD),
						isExternal = dcl.hasModifier(KtTokens.EXTERNAL_KEYWORD),
					),
			),
	)
}

/**
 * Constructor `val`/`var` parameters are indexed as properties so that
 * they appear in completion and navigation just like explicitly declared
 * properties.  Plain constructor or function parameters are skipped.
 */
private fun KaSession.analyzeParameter(
	filePath: String,
	dcl: KtParameter,
): JvmSymbol? {
	if (!dcl.hasValOrVar()) return null

	val propName = dcl.name ?: return null
	val visibility = dcl.jvmVisibility()
	if (visibility == JvmVisibility.PRIVATE) return null

	val pkg = dcl.containingKtFile.packageFqName.asString()
	val containingClass = dcl.containingClassInternalName()

	val paramSymbol = dcl.symbol as? KaValueParameterSymbol ?: return null
	val returnType = paramSymbol.returnType

	val qualifiedName =
		if (containingClass != null) {
			"$containingClass#$propName"
		} else {
			"$pkg#$propName"
		}

	return JvmSymbol(
		key = qualifiedName,
		sourceId = filePath,
		name = qualifiedName,
		shortName = propName,
		packageName = pkg,
		kind = JvmSymbolKind.PROPERTY,
		language = JvmSourceLanguage.KOTLIN,
		visibility = visibility,
		data =
			JvmFieldInfo(
				containingClassName = containingClass ?: "",
				typeName = kaTypeInternalName(returnType),
				typeDisplayName = kaTypeDisplayName(returnType),
				kotlin =
					KotlinPropertyInfo(
						isTypeNullable = returnType.isMarkedNullable,
					),
			),
	)
}

private fun KaSession.analyzeTypeAlias(
	filePath: String,
	dcl: KtTypeAlias,
): JvmSymbol? {
	val aliasName = dcl.name ?: return null
	val visibility = dcl.jvmVisibility()
	if (visibility == JvmVisibility.PRIVATE) return null

	val pkg = dcl.containingKtFile.packageFqName.asString()

	val aliasSymbol = dcl.symbol
	val expandedType = aliasSymbol.expandedType

	// Key convention mirrors KotlinMetadataScanner: dot-notation FQ name.
	val fqName = if (pkg.isEmpty()) aliasName else "$pkg.$aliasName"

	return JvmSymbol(
		key = fqName,
		sourceId = filePath,
		name = fqName,
		shortName = aliasName,
		packageName = pkg,
		kind = JvmSymbolKind.TYPE_ALIAS,
		language = JvmSourceLanguage.KOTLIN,
		visibility = visibility,
		data =
			JvmTypeAliasInfo(
				expandedTypeName = kaTypeInternalName(expandedType),
				expandedTypeDisplayName = kaTypeDisplayName(expandedType),
				typeParameters = aliasSymbol.typeParameters.map { it.name.asString() },
			),
	)
}
