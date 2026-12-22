package org.appdevforall.codeonthego.lsp.kotlin

import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.projects.api.Workspace
import java.nio.file.Path

/**
 * What KotlinLanguageServer needs from the compiler side. One instance per process. PR B passes
 * KotlinPayloadImpl directly; PR C passes one loaded through its own class loader (ADFA-7712).
 * Nothing here may name a compiler, IntelliJ or ktfmt type.
 */
interface KotlinPayload {
	/** Builds a backend for [layout]. Runs on the CompilerSession worker; blocking. */
	fun createBackend(
		workspace: Workspace,
		layout: KotlinModuleLayout,
		manager: IndexingServiceManager,
		intellijPluginRoot: Path,
	): KotlinBackend

	/** Formats Kotlin source. Needs no backend. */
	fun format(content: CharSequence): CodeFormatResult

	// [env] is KotlinDiagnosticExtra.env: the environment that produced the diagnostic. It carries
	// its own compiler, so these need no backend and keep working while a session rebuilds.
	fun importCandidates(
		env: Any,
		file: Path,
		referenceName: String,
	): ImportCandidates

	fun nullSafetyVariants(
		env: Any,
		file: Path,
		startOffset: Int,
		endOffset: Int,
	): List<NullSafetyVariant>
}
