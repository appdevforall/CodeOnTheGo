package org.appdevforall.codeonthego.indexing.jvm

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Identifies a JAR by the classes the scanner reads from it, so a library two projects reach through
 * different paths is indexed once: [CONTENT_PREFIX] and the first 16 bytes, in hex, of a SHA-256 over
 * the sorted (name, size, CRC-32) of each entry [CombinedJarScanner.isIndexableClassEntry] accepts,
 * read from the central directory. Entry times, compression and other entries do not count. Accepted
 * limitation: two versions of a class with equal name, size and CRC-32 count as equal. The format is
 * shared with ADFA-7441's pre-built index; change it only with a new prefix.
 *
 * A non-regular file, an unreadable zip, or an entry without size or CRC gets [pathIdentity], shared
 * with nothing and changing with the file's size and modified time. Does file I/O, so never call it on the main thread.
 */
internal object JarContentIdentity {
	/** Prefix and scheme version of a content identity. */
	const val CONTENT_PREFIX = "c1:"

	/** Prefix of [pathIdentity], followed by the file's length, modified time and absolute path. */
	const val PATH_PREFIX = "p:"

	fun identityOf(jar: File): String {
		// Not opened: opening a FIFO for reading blocks until a writer appears.
		if (!jar.isFile) return pathIdentity(jar)
		val entries =
			try {
				ZipFile(jar).use { zip ->
					zip
						.entries()
						.asSequence()
						.filter { CombinedJarScanner.isIndexableClassEntry(it.name) }
						.map { Triple(it.name, it.size, it.crc) }
						.toList()
				}
			} catch (_: Exception) {
				return pathIdentity(jar)
			}
		if (entries.any { it.second < 0 || it.third < 0 }) return pathIdentity(jar)

		val digest = MessageDigest.getInstance("SHA-256")
		for ((name, size, crc) in entries.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))) {
			digest.update(name.toByteArray(Charsets.UTF_8))
			digest.update(0.toByte())
			digest.update(longBytes(size))
			digest.update(longBytes(crc))
		}
		return CONTENT_PREFIX + digest.digest().take(16).joinToString("") { "%02x".format(it) }
	}

	fun pathIdentity(jar: File): String = PATH_PREFIX + "${jar.length()}:${jar.lastModified()}:" + jar.absolutePath

	private fun longBytes(value: Long) = ByteArray(8) { i -> (value ushr (56 - 8 * i)).toByte() }
}
