package org.appdevforall.codeonthego.lsp.kotlin.compiler.modules

import io.sentry.Sentry
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.isMissingClasspathFile
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.compiler.services.ProjectStructureProvider
import org.jetbrains.kotlin.com.intellij.openapi.module.Module
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.extension
import kotlin.io.path.isDirectory

private val logger = LoggerFactory.getLogger(AbstractSourceModule::class.java)

/**
 * The `.kt` and `.java` files under [root], not following symlinked folders. A build or a delete can
 * remove a folder while it is being walked; `Path.walk` throws there, and the indexer's scope has no
 * exception handler, so this skips what cannot be read and goes on.
 */
internal fun sourceFilesUnder(
	root: Path,
	onSourceFile: (Path) -> Unit = {},
): List<Path> {
	val files = mutableListOf<Path>()
	Files.walkFileTree(
		root,
		object : SimpleFileVisitor<Path>() {
			override fun visitFile(
				file: Path,
				attrs: BasicFileAttributes,
			): FileVisitResult {
				// A symlink to a folder arrives here too.
				if ((file.extension == "kt" || file.extension == "java") && !file.isDirectory()) {
					files.add(file)
					onSourceFile(file)
				}
				return FileVisitResult.CONTINUE
			}

			override fun visitFileFailed(
				file: Path,
				exc: IOException,
			): FileVisitResult {
				skipped(file, exc)
				return FileVisitResult.CONTINUE
			}

			override fun postVisitDirectory(
				dir: Path,
				exc: IOException?,
			): FileVisitResult {
				if (exc != null) skipped(dir, exc)
				return FileVisitResult.CONTINUE
			}
		},
	)
	return files
}

private fun skipped(
	path: Path,
	error: IOException,
) {
	if (error.isMissingClasspathFile() || error is NotDirectoryException) {
		logger.debug("Skipping {}: it is gone", path, error)
	} else {
		logger.error("Failed to walk {}", path, error)
		Sentry.captureException(error)
	}
}

internal abstract class AbstractSourceModule(
	project: Project,
	directRegularDependencies: List<KtModule>,
) : AbstractKtModule(project, directRegularDependencies) {
	override fun computeFiles(extended: Boolean): Sequence<VirtualFile> =
		contentRoots
			.asSequence()
			.flatMap { sourceFilesUnder(it) }
			.mapNotNull {
				project.read {
					VirtualFileManager.getInstance().findFileByNioPath(it)
				}
			}

	/**
	 * Membership is decided by path rather than by a frozen snapshot of
	 * [VirtualFile] instances. This keeps the content scope consistent with
	 * [ProjectStructureProvider.getModule], which resolves files to this module
	 * by path (`findModuleForSourceId`).
	 *
	 * A snapshot-based scope (`filesScope`) goes stale whenever a source file is
	 * created, or its [VirtualFile] instance changes due to a VFS refresh (e.g.
	 * right after a build). The file is then still mapped to this module by path
	 * but is absent from the scope, which makes the Analysis API reject it with
	 * `KaBaseIllegalPsiException` ("element cannot be analyzed in the context of
	 * the current session"). The predicate below mirrors the [computeFiles]
	 * filter and `findModuleForSourceId`, so the two can never disagree.
	 */
	override fun computeBaseContentScope(): GlobalSearchScope =
		object : GlobalSearchScope(project) {
			override fun contains(file: VirtualFile): Boolean {
				if (file.fileSystem.protocol != "file") return false
				val ext = file.extension
				if (ext != "kt" && ext != "java") return false
				val path = runCatching { file.toNioPath() }.getOrNull() ?: return false
				return contentRoots.any { root -> path == root || path.startsWith(root) }
			}

			override fun isSearchInModuleContent(aModule: Module): Boolean = true

			override fun isSearchInLibraries(): Boolean = false
		}
}
