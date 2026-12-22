package org.appdevforall.codeonthego.lsp.kotlin

import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeNullSafetyVariants
import org.appdevforall.codeonthego.lsp.kotlin.compiler.AbstractCompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.compiler.Compiler
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinProjectModel
import org.appdevforall.codeonthego.lsp.kotlin.format.KotlinCodeFormatter
import org.appdevforall.codeonthego.lsp.kotlin.utils.NullSafetyVariant
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.utils.Environment
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.slf4j.LoggerFactory
import java.nio.file.Path

/** The compiler side of the Kotlin language server (ADFA-7712). See [KotlinPayload]. */
object KotlinPayloadImpl : KotlinPayload {
	private val logger = LoggerFactory.getLogger(KotlinPayloadImpl::class.java)

	override fun createBackend(
		workspace: Workspace,
		layout: KotlinModuleLayout,
		manager: IndexingServiceManager,
		intellijPluginRoot: Path,
	): KotlinBackend {
		logger.info("Creating analysis session")

		val jvmTarget =
			JvmTarget.fromString(IJdkDistributionProvider.DEFAULT_JAVA_VERSION)
				?: JvmTarget.JVM_21

		val model = KotlinProjectModel(manager.registry)
		model.update(workspace, JvmPlatforms.jvmPlatformByTargetVersion(jvmTarget))

		return KotlinBackendImpl(
			Compiler(
				layout = layout,
				projectModel = model,
				intellijPluginRoot = intellijPluginRoot,
				jdkHome = Environment.JAVA_HOME.toPath(),
				jdkRelease = IJdkDistributionProvider.DEFAULT_JAVA_RELEASE,
				languageVersion = LanguageVersion.LATEST_STABLE,
			),
		)
	}

	override fun format(content: CharSequence): CodeFormatResult = KotlinCodeFormatter.format(content)

	override fun importCandidates(
		env: Any,
		file: Path,
		referenceName: String,
	): ImportCandidates = computeImportCandidates(env as AbstractCompilationEnvironment, file, referenceName)

	override fun nullSafetyVariants(
		env: Any,
		file: Path,
		startOffset: Int,
		endOffset: Int,
	): List<NullSafetyVariant> = computeNullSafetyVariants(env as AbstractCompilationEnvironment, file, startOffset, endOffset)
}
