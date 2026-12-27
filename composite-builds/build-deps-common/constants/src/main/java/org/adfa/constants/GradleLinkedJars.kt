package org.adfa.constants

/**
 * Names the jars a packaged Gradle distribution leaves out because `localMvnRepository` carries the
 * same bytes (ADFA-7861). It sits in the distribution's top folder. A distribution without it is complete.
 */
const val GRADLE_LINKED_JARS_FILE = "cogo-linked-jars.txt"

/**
 * One line of [GRADLE_LINKED_JARS_FILE].
 *
 * @property link path of the missing jar, relative to the distribution's top folder.
 * @property target path of the same jar, relative to `localMvnRepository`.
 * @property sha256 hash of the target. The build checks it; the device does not, to keep setup fast.
 */
data class GradleLinkedJar(
	val link: String,
	val target: String,
	val sha256: String,
)

private val sha256Format = Regex("[0-9a-f]{64}")
private val blanks = Regex("\\s+")

/**
 * Parses [text], the content of [GRADLE_LINKED_JARS_FILE]: `link target sha256` per line. The build and
 * the device share this, so a list the build accepts is one the device can use.
 *
 * @throws IllegalArgumentException on a malformed line, or a path that could leave its folder.
 */
fun parseGradleLinkedJars(text: String): List<GradleLinkedJar> =
	text.lines().map(String::trim).filter(String::isNotEmpty).map { line ->
		val fields = line.split(blanks)
		require(fields.size == 3) { "$GRADLE_LINKED_JARS_FILE: expected 'link target sha256': $line" }
		val (link, target, sha256) = fields
		require(isPlainRelativePath(link) && link.startsWith("lib/") && link.endsWith(".jar")) {
			"$GRADLE_LINKED_JARS_FILE: not a jar under lib/: $link"
		}
		require(isPlainRelativePath(target) && target.endsWith(".jar")) {
			"$GRADLE_LINKED_JARS_FILE: not a jar in the library: $target"
		}
		require(sha256Format.matches(sha256)) { "$GRADLE_LINKED_JARS_FILE: not a SHA-256: $line" }
		GradleLinkedJar(link, target, sha256)
	}

/** No empty segment also means not absolute. */
private fun isPlainRelativePath(path: String): Boolean =
	'\\' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
