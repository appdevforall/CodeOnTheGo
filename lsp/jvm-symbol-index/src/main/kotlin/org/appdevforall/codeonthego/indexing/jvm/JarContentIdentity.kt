package org.appdevforall.codeonthego.indexing.jvm

import org.slf4j.LoggerFactory
import java.io.File
import java.nio.ByteBuffer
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
	private val log = LoggerFactory.getLogger(JarContentIdentity::class.java)

	/** Prefix and scheme version of a content identity. */
	const val CONTENT_PREFIX = "c1:"

	/** Prefix of [pathIdentity], followed by the file's length, modified time and absolute path. */
	const val PATH_PREFIX = "p:"

	fun identityOf(jar: File): String {
		// Not opened: opening a FIFO for reading blocks until a writer appears.
		if (!jar.isFile) return pathIdentity(jar)
		return try {
			ZipFile(jar).use { zip -> identityOf(zip, jar) }
		} catch (e: Exception) {
			log.warn("Could not read the classes of {}; identifying it by its path", jar, e)
			pathIdentity(jar)
		}
	}

	/**
	 * The identity of [zip], already open on [jar], equal to [identityOf] of [jar] while the file is
	 * unchanged. [CombinedJarScanner.scan] checks it against the identity a scan was submitted under,
	 * so the identity and the rows come from the same open file even when the path is rewritten.
	 * Rethrows a failure to read [zip]'s entries, which [identityOf] of [jar] turns into [pathIdentity].
	 */
	fun identityOf(
		zip: ZipFile,
		jar: File,
	): String {
		val entries = ArrayList<Entry>()
		val all = zip.entries()
		while (all.hasMoreElements()) {
			val e = all.nextElement()
			if (!CombinedJarScanner.isIndexableClassEntry(e.name)) continue
			if (e.size < 0 || e.crc < 0) return pathIdentity(jar)
			entries.add(Entry(e.name, e.name.toByteArray(Charsets.UTF_8), e.size, e.crc))
		}
		entries.sortWith(compareBy<Entry>({ it.name }, { it.size }, { it.crc }))

		var total = 0
		for (e in entries) total += e.nameBytes.size + 1 + 16
		val buffer = ByteBuffer.allocate(total)
		for (e in entries) {
			buffer.put(e.nameBytes)
			buffer.put(0.toByte())
			buffer.putLong(e.size)
			buffer.putLong(e.crc)
		}
		val digest = MessageDigest.getInstance("SHA-256")
		digest.update(buffer.array())
		val hash = digest.digest()

		val chars = CharArray(32)
		for (i in 0 until 16) {
			val v = hash[i].toInt() and 0xff
			chars[2 * i] = HEX[v ushr 4]
			chars[2 * i + 1] = HEX[v and 0x0f]
		}
		return CONTENT_PREFIX + String(chars)
	}

	fun pathIdentity(jar: File): String = PATH_PREFIX + "${jar.length()}:${jar.lastModified()}:" + jar.absolutePath

	private val HEX = "0123456789abcdef".toCharArray()

	private class Entry(
		val name: String,
		val nameBytes: ByteArray,
		val size: Long,
		val crc: Long,
	)
}
