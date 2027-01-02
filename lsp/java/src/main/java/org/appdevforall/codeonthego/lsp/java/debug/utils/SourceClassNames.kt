package org.appdevforall.codeonthego.lsp.java.debug.utils

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.pathString
import kotlin.io.path.useLines

private val logger = LoggerFactory.getLogger("SourceClassNames")

private val PACKAGE_LINE = Regex("""^\s*package\s+([\w.]+)""")

/**
 * The classes that [file] most likely holds, by its package line and its name. For a file that the
 * project or the index does not know yet: the app's `Application` is loaded before the debugger
 * attaches, so a breakpoint in it can't wait for its class to load. Reads the file.
 */
internal fun classNamesFromSource(file: Path): List<String> {
	val packageName =
		try {
			file.useLines { lines -> lines.firstNotNullOfOrNull { PACKAGE_LINE.find(it)?.groupValues?.get(1) } }.orEmpty()
		} catch (e: IOException) {
			logger.debug("Cannot read the package of {}", file, e)
			return emptyList()
		}
	val name = file.nameWithoutExtension
	if (isKotlinSource(file.pathString)) return kotlinBinaryNames(packageName, name, emptyList())
	return listOf(if (packageName.isEmpty()) name else "$packageName.$name")
}
