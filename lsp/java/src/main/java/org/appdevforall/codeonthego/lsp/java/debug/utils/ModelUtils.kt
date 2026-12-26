package org.appdevforall.codeonthego.lsp.java.debug.utils

import com.sun.jdi.Location
import org.appdevforall.codeonthego.indexing.jvm.KT_SOURCE_FILE_META_INDEX_KEY
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSession
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.slf4j.LoggerFactory
import java.io.File
import org.appdevforall.codeonthego.lsp.debug.model.Location as LspLocation

private val logger = LoggerFactory.getLogger("ModelUtilsKt")

/**
 * Get the [LspLocation] representation of this [Location].
 *
 * @param useDeclTypeName Whether to the [Location.declaringType] to get the name of the declaring
 * type of this location.
 * @param session The current javac session, or null if the carrier hasn't been loaded yet (e.g.
 * no `.java` file has been touched this session) -- source-path resolution is skipped in that
 * case, same as when no matching source is found.
 */
fun Location.asLspLocation(
	useDeclTypeName: Boolean = true,
	session: IJavaCompilerSession?,
): LspLocation {
	if (declaringType().isKotlinType) {
		return asKotlinLspLocation()
	}

	val projectManager = ProjectManagerImpl.getInstance()
	val path =
		session?.let { s ->
			projectManager.workspace
				?.subProjects
				?.filterIsInstance<ModuleProject>()
				?.mapNotNull { moduleProject ->
					var path: String? = null
					if (useDeclTypeName) {
						val className = declaringType().name()
						logger.debug("finding source file for decl class: '{}'", className)
						path = s.findSourceFilePath(moduleProject, className)
					}

					if (path == null) {
						val className =
							(this.sourcePathOrNull() ?: "")
								.replace('/', '.')
								.substringBeforeLast(".java")
						logger.debug("finding source file for class: '{}'", className)
						path = s.findSourceFilePath(moduleProject, className)
					}

					if (path == null) {
						logger.info("No source found for location: {}", this)
					}

					path
				}?.firstOrNull() // TODO: Maybe allow the user to choose which source file to open?
		}

	val source =
		if (path != null) {
			Source(
				name = path.substringAfterLast('/'),
				path = path,
			)
		} else {
			// The source path is relative to a source root (e.g. "com/example/Foo.java"). Looking it up
			// there works even without a session, such as at the first breakpoint hit before a .java
			// file has loaded the carrier, unlike findSourceFilePath() above.
			val relativePath = sourcePathOrNull()
			val resolved = relativePath?.let(::resolveInSourceRoots)
			if (resolved == null) {
				logger.warn("No source file found for location {}; navigating to it will do nothing", this)
			}
			Source(
				name = sourceNameOrNull() ?: "",
				path = resolved?.absolutePath ?: relativePath ?: "",
			)
		}

	return LspLocation(
		source = source,
		// -1 because we get 1-indexed line numbers from JDI
		// but IDE expects 0-indexed line numbers
		line = lineNumberInSource() - 1,
		column = null,
	)
}

/**
 * The [LspLocation] for a Kotlin location, reported in the file the user can open.
 *
 * Inside a body inlined from elsewhere the Java-stratum line is a synthetic number past the end of
 * the caller's file, so the editor is asked to highlight a line that does not exist. The
 * `KotlinDebug` stratum maps that line back to the call site the user wrote, which is a real line in
 * this same file and round-trips to a breakpoint. The call-stack row keeps the Kotlin stratum, which
 * names the library file the code was written in, so the two disagree inside an inlined body by
 * design.
 */
private fun Location.asKotlinLspLocation(): LspLocation {
	val relativePath = sourcePathOrNull()
	val resolved = relativePath?.let(::resolveInSourceRoots)

	if (resolved == null) {
		logger.info("No source found for Kotlin location: {}", this)
	}

	val source =
		if (resolved != null) {
			Source(name = resolved.name, path = resolved.absolutePath)
		} else {
			Source(
				name = sourceNameOrNull() ?: "",
				path = relativePath ?: "",
			)
		}

	return LspLocation(
		source = source,
		line = (inlineCallSiteLineOrNull() ?: lineNumberInSource()) - 1,
		column = null,
	)
}

/**
 * Resolve a stratum-relative source path to a file on disk.
 *
 * JDI builds that path from the class's package plus its `SourceFile` name, so it only addresses a
 * real file where the directory layout mirrors the package. Kotlin does not require that, so a file
 * under `src/main/kotlin/util/` declaring `package com.example.util` is looked up at
 * `com/example/util/...` and missed. The fallback asks the Kotlin file index, which already records
 * every project `.kt` file by its declared package and is refreshed on sync.
 */
private fun resolveInSourceRoots(relativePath: String): File? {
	val modules =
		ProjectManagerImpl
			.getInstance()
			.workspace
			?.subProjects
			?.filterIsInstance<ModuleProject>()
			.orEmpty()

	val byPath =
		modules.firstNotNullOfOrNull { module ->
			module
				.getCompileSourceDirectories()
				.map { dir -> File(dir, relativePath) }
				.firstOrNull(File::isFile)
		}
	if (byPath != null) {
		return byPath
	}

	val fileName = relativePath.substringAfterLast('/')
	val packageFqName = relativePath.substringBeforeLast('/', "").replace('/', '.')
	return ProjectManagerImpl
		.getInstance()
		.indexingServiceManager
		.registry
		.get(KT_SOURCE_FILE_META_INDEX_KEY)
		?.getFilePathsForPackage(packageFqName)
		?.map(::File)
		?.firstOrNull { candidate -> candidate.name == fileName }
}
