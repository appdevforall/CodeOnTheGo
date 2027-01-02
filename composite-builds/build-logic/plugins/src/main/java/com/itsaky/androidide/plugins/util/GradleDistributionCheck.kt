package com.itsaky.androidide.plugins.util

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.decoder.BrotliInputStream
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.adfa.constants.GradleLinkedJar
import org.adfa.constants.parseGradleLinkedJars
import org.gradle.api.GradleException
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Fails unless a packaged Gradle distribution is usable on device: each jar Quick Build links is in its
 * `lib/` or on its list of linked jars, and each listed jar is in the library archive packaged beside it
 * with the listed content (ADFA-7861).
 *
 * @param distribution the distribution's `.zip` or `.zip.br`.
 * @param library the `localMvnRepository` archive of the same build type. Read only if there is a list.
 * @param distName the distribution's top folder.
 * @param quickBuildJars file names of the jars Quick Build links from the distribution.
 * @return the linked jars, empty for a complete distribution.
 */
fun checkGradleDistribution(
	distribution: File,
	library: File,
	distName: String,
	quickBuildJars: Collection<String>,
): List<GradleLinkedJar> {
	val listEntry = "$distName/$GRADLE_LINKED_JARS_FILE"
	var linked = emptyList<GradleLinkedJar>()
	val entries =
		readZip(distribution, setOf(listEntry)) { _, input ->
			linked =
				try {
					parseGradleLinkedJars(input.readBytes().toString(Charsets.UTF_8))
				} catch (e: IllegalArgumentException) {
					throw GradleException("${distribution.name}: ${e.message}", e)
				}
		}

	val links = linked.map { it.link }.toSet()
	quickBuildJars.forEach { name ->
		if ("$distName/lib/$name" !in entries && "lib/$name" !in links) {
			throw GradleException(
				"$distName/lib/$name is missing from ${distribution.name}, and its $GRADLE_LINKED_JARS_FILE " +
					"does not list it. quickBuildDaemonZip excludes $name on the promise that the " +
					"distribution supplies it, so the daemon would start with no copy at all. Either drop " +
					"it from quickBuildDistLinkedJars and let the zip carry it, or correct the name.",
			)
		}
	}
	if (linked.isNotEmpty()) {
		requireInLibrary(linked, distribution, library)
	}
	return linked
}

private fun requireInLibrary(
	linked: List<GradleLinkedJar>,
	distribution: File,
	library: File,
) {
	if (!library.isFile) {
		throw GradleException(
			"${distribution.name} links ${linked.size} jars to ${library.absolutePath}, which is absent. " +
				"Download the assets again.",
		)
	}
	val found = mutableMapOf<String, String>()
	readZip(library, linked.map { it.target }.toSet()) { name, input -> found[name] = sha256(input) }
	val problems =
		linked.mapNotNull { jar ->
			when (found[jar.target]) {
				null -> "${jar.link}: ${jar.target} is missing"
				jar.sha256 -> null
				else -> "${jar.link}: ${jar.target} has other content than listed"
			}
		}
	if (problems.isNotEmpty()) {
		throw GradleException(
			"Gradle would not start on device. ${distribution.name} links jars that ${library.name} does " +
				"not carry, so the two are not from the same dev-assets deploy:\n" + problems.joinToString("\n"),
		)
	}
}

/** Calls [visit] for each entry named in [wanted], and returns the names of all entries. */
private fun readZip(
	archive: File,
	wanted: Set<String>,
	visit: (String, InputStream) -> Unit,
): Set<String> {
	if (archive.extension != "br") {
		return ZipFile(archive).use { zip ->
			wanted.forEach { name -> zip.getEntry(name)?.let { entry -> zip.getInputStream(entry).use { visit(name, it) } } }
			zip
				.entries()
				.asSequence()
				.map { it.name }
				.toSet()
		}
	}
	Brotli4jLoader.ensureAvailability()
	val names = mutableSetOf<String>()
	ZipInputStream(BrotliInputStream(archive.inputStream().buffered()).buffered()).use { zip ->
		generateSequence { zip.nextEntry }.forEach { entry ->
			names += entry.name
			if (entry.name in wanted) visit(entry.name, zip)
		}
	}
	return names
}

private fun sha256(input: InputStream): String {
	val digest = MessageDigest.getInstance("SHA-256")
	val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
	while (true) {
		val read = input.read(buffer)
		if (read < 0) break
		digest.update(buffer, 0, read)
	}
	return digest.digest().joinToString("") { "%02x".format(it) }
}
