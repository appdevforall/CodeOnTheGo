package org.appdevforall.codeonthego.assets

import org.adfa.constants.GRADLE_DISTRIBUTION_NAME
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.adfa.constants.GradleLinkedJar
import org.adfa.constants.parseGradleLinkedJars
import org.appdevforall.codeonthego.utils.Environment
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Links the jars the packaged Gradle distribution leaves out to the same jars in `localMvnRepository`
 * (ADFA-7861). Without them Gradle does not start.
 */
object GradleJarLinks {
	private val log = LoggerFactory.getLogger(GradleJarLinks::class.java)

	/**
	 * True if every listed jar is readable, or there is no list; false if the list itself cannot be read.
	 * Changes nothing and reads little (the list, and one stat per jar), so the main thread may call it.
	 */
	fun isComplete(gradleHome: Path = Environment.GRADLE_DISTS.toPath().resolve(GRADLE_DISTRIBUTION_NAME)): Boolean =
		try {
			unresolvedJars(gradleHome).isEmpty()
		} catch (e: IOException) {
			log.warn("Could not read the list of linked Gradle jars", e)
			false
		} catch (e: IllegalArgumentException) {
			log.warn("The list of linked Gradle jars is malformed", e)
			false
		}

	private fun unresolvedJars(gradleHome: Path): List<GradleLinkedJar> {
		val list = gradleHome.resolve(GRADLE_LINKED_JARS_FILE)
		if (!Files.isRegularFile(list)) return emptyList()
		return parseGradleLinkedJars(String(Files.readAllBytes(list), Charsets.UTF_8))
			.filterNot { Files.isRegularFile(gradleHome.resolve(it.link)) }
	}

	/**
	 * Makes every jar named in [GRADLE_LINKED_JARS_FILE] readable in [gradleHome]. Jars that already are
	 * stay as they are, so this can run at any time. Does nothing when the distribution has no list.
	 *
	 * Handles every jar before it throws, so one that is missing or cannot be placed does not cost the
	 * others theirs. The first failure is thrown; the rest are its suppressed exceptions.
	 *
	 * @param gradleHome exists so tests can point at a fake distribution, as does [repository].
	 * @param createLink exists so tests can force the copy fallback.
	 * @return the number of jars linked or copied by this call.
	 * @throws FileNotFoundException if the library lacks a jar.
	 * @throws IOException if a jar can be neither linked nor copied.
	 * @throws IllegalArgumentException if the list is malformed.
	 */
	@Synchronized
	@Throws(IOException::class)
	fun ensure(
		gradleHome: Path = Environment.GRADLE_DISTS.toPath().resolve(GRADLE_DISTRIBUTION_NAME),
		repository: Path = Environment.LOCAL_MAVEN_DIR.toPath(),
		createLink: (Path, Path) -> Unit = { link, target -> Files.createSymbolicLink(link, target) },
	): Int {
		val (present, missing) = unresolvedJars(gradleHome).partition { Files.isRegularFile(repository.resolve(it.target)) }
		val failures = mutableListOf<IOException>()
		if (missing.isNotEmpty()) {
			failures +=
				FileNotFoundException(
					"Gradle cannot start: $repository lacks ${missing.joinToString { it.target }}",
				)
		}
		present.forEach {
			try {
				place(gradleHome.resolve(it.link), repository.resolve(it.target), createLink)
			} catch (e: IOException) {
				failures += IOException("Gradle cannot start: could not link or copy ${it.link}", e)
			}
		}
		failures.firstOrNull()?.let { first ->
			failures.drop(1).forEach(first::addSuppressed)
			throw first
		}
		if (present.isNotEmpty()) {
			log.info("Linked {} Gradle jars to {}", present.size, repository)
		}
		return present.size
	}

	/** Builds the link beside [link] and renames it into place, so a killed app leaves no partial jar. */
	private fun place(
		link: Path,
		target: Path,
		createLink: (Path, Path) -> Unit,
	) {
		Files.createDirectories(link.parent)
		val temp = link.resolveSibling("${link.fileName}.tmp")
		Files.deleteIfExists(temp)
		try {
			try {
				createLink(temp, link.parent.relativize(target))
			} catch (e: IOException) {
				copyInstead(target, temp, e)
			} catch (e: UnsupportedOperationException) {
				copyInstead(target, temp, e)
			}
			Files.move(temp, link, StandardCopyOption.ATOMIC_MOVE)
		} finally {
			Files.deleteIfExists(temp)
		}
	}

	private fun copyInstead(
		source: Path,
		target: Path,
		cause: Exception,
	) {
		log.warn("Symlink {} -> {} failed ({}), copying", target, source, cause.toString())
		Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
	}
}
