package org.appdevforall.codeonthego.lsp.kotlin.compiler

import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.utils.DocumentUtils
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileSystem
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.pathString

internal class Compiler(
	layout: KotlinModuleLayout,
	projectModel: KotlinProjectModel,
	intellijPluginRoot: Path,
	jdkHome: Path,
	jdkRelease: Int,
	languageVersion: LanguageVersion = DEFAULT_LANGUAGE_VERSION,
) : AutoCloseable {
	private val logger = LoggerFactory.getLogger(Compiler::class.java)

	@Suppress("JoinDeclarationAndAssignment")
	private val defaultCompilationEnv: CompilationEnvironment

	val fileSystem: VirtualFileSystem

	val defaultKotlinParser: KtPsiFactory
		get() = defaultCompilationEnv.parser

	init {
		defaultCompilationEnv =
			CompilationEnvironment(
				name = "default",
				kind = CompilationKind.Default,
				layout = layout,
				ktProject = projectModel,
				intellijPluginRoot = intellijPluginRoot,
				jdkHome = jdkHome,
				jdkRelease = jdkRelease,
				languageVersion = languageVersion,
				enableParserEventSystem = true,
			)

		// must be initialized AFTER the compilation env has been initialized
		fileSystem =
			VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.FILE_PROTOCOL)
	}

	fun refreshSources() {
		defaultCompilationEnv.refreshSources()
	}

	fun updateLanguageClient(client: ILanguageClient?) {
		defaultCompilationEnv.languageClient = client
		// TODO: update client for script env once we have one
	}

	fun compilationKindFor(file: Path): CompilationKind {
		if (CompilationKind.Default.acceptsFile(file)) return CompilationKind.Default
		if (CompilationKind.Script.acceptsFile(file)) return CompilationKind.Script
		throw IllegalStateException("Cannot get compilation kind for file: ${file.pathString}. It may not be supported.")
	}

	/**
	 * The environment for [file], or null when there is none. A `.kts` has no environment yet;
	 * this returns null for it rather than letting the kind-based overload's
	 * [UnsupportedOperationException] escape into an LSP request on an open build script. A file
	 * its module's selected variant does not compile has none either, so it gets no analysis.
	 */
	fun compilationEnvironmentFor(file: Path): CompilationEnvironment? {
		if (!DocumentUtils.isKotlinFile(file)) return null
		if (IProjectManager.getInstance().workspace?.isOutsideSelectedVariant(file) == true) return null
		return compilationEnvironmentForKotlinPath(file)
	}

	/**
	 * As [compilationEnvironmentFor], but without checking that [file] exists: for a Kotlin path that
	 * was deleted or renamed away, whose environment still holds its index entries.
	 */
	fun compilationEnvironmentForKotlinPath(file: Path): CompilationEnvironment? {
		val kind = compilationKindFor(file)
		if (kind == CompilationKind.Script) return null

		return compilationEnvironmentFor(kind)
	}

	fun compilationEnvironmentFor(compilationKind: CompilationKind): CompilationEnvironment =
		when (compilationKind) {
			CompilationKind.Default -> defaultCompilationEnv
			CompilationKind.Script -> throw UnsupportedOperationException("Not supported yet")
		}

	override fun close() {
		defaultCompilationEnv.close()
	}
}
