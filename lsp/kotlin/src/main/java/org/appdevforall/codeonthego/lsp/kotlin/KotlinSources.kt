package org.appdevforall.codeonthego.lsp.kotlin

import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer.Companion.KOTLIN_SCRIPT_EXTENSION
import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer.Companion.KOTLIN_SOURCE_EXTENSION
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.stream.Stream
import kotlin.io.path.extension

private val logger = LoggerFactory.getLogger("org.appdevforall.codeonthego.lsp.kotlin.KotlinSources")

/**
 * True if [root] holds a .kt or .kts file. A walk that fails counts as true: Gradle rewrites
 * build/generated roots during a build, and a failed check must cost a build, not the compiler.
 */
internal fun containsKotlinSource(
	root: Path,
	walk: (Path) -> Stream<Path> = { Files.walk(it) },
): Boolean =
	try {
		Files.isDirectory(root) &&
			walk(root).use { paths ->
				paths.anyMatch { it.extension == KOTLIN_SOURCE_EXTENSION || it.extension == KOTLIN_SCRIPT_EXTENSION }
			}
	} catch (e: IOException) {
		logger.warn("Could not read {}; assuming it has Kotlin sources", root, e)
		true
	} catch (e: UncheckedIOException) {
		logger.warn("Could not read {}; assuming it has Kotlin sources", root, e)
		true
	}
