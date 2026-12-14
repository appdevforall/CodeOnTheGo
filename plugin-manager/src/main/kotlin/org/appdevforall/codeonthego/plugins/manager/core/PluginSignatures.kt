package org.appdevforall.codeonthego.plugins.manager.core

import org.slf4j.LoggerFactory
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/** How an incoming plugin file's signature compares with the installed copy's. */
internal enum class SignatureComparison(
	/** Whether the incoming file may replace the installed one. */
	val allowsReplace: Boolean,
) {
	SAME(true),

	/** Neither file is signed: a locally built plugin over a locally built copy (ADFA-7217). */
	BOTH_UNSIGNED(true),

	/** One file is signed and the other is not, so they can't be shown to come from the same author. */
	ONE_UNSIGNED(false),

	DIFFERENT(false),

	/**
	 * A file carries signature data that couldn't be read, or couldn't be checked for any. It may be
	 * signed, so it is never taken for an unsigned file.
	 */
	UNREADABLE(false),
}

/** A plugin file's signature, as [compareSignatures] compares it. */
internal sealed interface SignatureRead {
	class Signed(
		val hash: ByteArray,
	) : SignatureRead

	/** The file carries no signature data at all. */
	data object Unsigned : SignatureRead

	/** The file's signature couldn't be read, or the file couldn't be checked for one. */
	data object Unreadable : SignatureRead
}

/**
 * Classifies [file] from its `PluginLoader.getSignatureHash` result. That hash is null both for an
 * unsigned file and for one whose signature couldn't be read (an exception, or a package that
 * doesn't parse with its certificates), so a null hash counts as unsigned only when the file
 * carries no signature data.
 */
internal fun readSignature(
	hash: ByteArray?,
	file: File,
): SignatureRead =
	when {
		hash != null -> SignatureRead.Signed(hash)
		hasSignatureData(file) == false -> SignatureRead.Unsigned
		else -> SignatureRead.Unreadable
	}

internal fun compareSignatures(
	incoming: SignatureRead,
	existing: SignatureRead,
): SignatureComparison =
	when {
		incoming is SignatureRead.Unreadable || existing is SignatureRead.Unreadable -> SignatureComparison.UNREADABLE
		incoming is SignatureRead.Unsigned && existing is SignatureRead.Unsigned -> SignatureComparison.BOTH_UNSIGNED
		incoming is SignatureRead.Unsigned || existing is SignatureRead.Unsigned -> SignatureComparison.ONE_UNSIGNED
		(incoming as SignatureRead.Signed).hash.contentEquals((existing as SignatureRead.Signed).hash) -> SignatureComparison.SAME
		else -> SignatureComparison.DIFFERENT
	}

private val log = LoggerFactory.getLogger("PluginSignatures")

private val V1_SIGNATURE_SUFFIXES = listOf(".SF", ".RSA", ".DSA", ".EC")
private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
private const val EOCD_SIGNATURE = 0x06054b50
private const val EOCD_MIN_SIZE = 22
private const val ZIP_MAX_COMMENT = 0xffff

/**
 * Whether [file] carries APK signature data: a v1 (JAR) signature file anywhere under `META-INF/`, or an
 * APK Signing Block (v2 and later) just before the ZIP central directory. Null when the file
 * can't be read as a ZIP, or its central directory can't be found (ZIP64 included).
 */
internal fun hasSignatureData(file: File): Boolean? =
	try {
		val v1 =
			ZipFile(file).use { zip ->
				zip.entries().asSequence().any { entry ->
					// Any depth: Android's v1 verifier (StrictJarFile/StrictJarVerifier) also reads nested
					// signature files, and counting more files as signed can only make a file Unreadable.
					val name = entry.name.uppercase()
					name.startsWith("META-INF/") && V1_SIGNATURE_SUFFIXES.any(name::endsWith)
				}
			}
		if (v1) true else hasApkSigningBlock(file)
	} catch (e: Exception) {
		// IOException for most damage, but Android's ZipFile also throws IllegalArgumentException
		// for a malformed entry name: whatever stops the check leaves the file Unreadable.
		log.warn("Could not inspect {} for signature data", file.name, e)
		null
	}

/**
 * Null when no end of central directory record ends the file (its comment length must reach the
 * last byte, so a record-like run inside a comment is skipped), when the central directory it
 * names doesn't end where the record starts, or when it names a ZIP64 offset.
 */
private fun hasApkSigningBlock(file: File): Boolean? =
	RandomAccessFile(file, "r").use { raf ->
		val length = raf.length()
		if (length < EOCD_MIN_SIZE) return null
		val tailStart = maxOf(0L, length - EOCD_MIN_SIZE - ZIP_MAX_COMMENT)
		val tail = ByteArray((length - tailStart).toInt())
		raf.seek(tailStart)
		raf.readFully(tail)
		var eocd = tail.size - EOCD_MIN_SIZE
		while (eocd >= 0 &&
			(littleEndianInt(tail, eocd) != EOCD_SIGNATURE || eocd + EOCD_MIN_SIZE + littleEndianShort(tail, eocd + 20) != tail.size)
		) {
			eocd--
		}
		if (eocd < 0) return null
		val centralDirectory = littleEndianInt(tail, eocd + 16).toLong() and 0xffffffffL
		val centralDirectorySize = littleEndianInt(tail, eocd + 12).toLong() and 0xffffffffL
		// As Android requires: the central directory ends where the end record starts. A wrong offset
		// that ZipFile reads past (it locates entries by the size) is not taken for "no block".
		if (centralDirectory == 0xffffffffL || centralDirectory + centralDirectorySize != tailStart + eocd) return null
		if (centralDirectory < APK_SIG_BLOCK_MAGIC.size) return false
		val magic = ByteArray(APK_SIG_BLOCK_MAGIC.size)
		raf.seek(centralDirectory - magic.size)
		raf.readFully(magic)
		magic.contentEquals(APK_SIG_BLOCK_MAGIC)
	}

private fun littleEndianShort(
	bytes: ByteArray,
	at: Int,
): Int = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

private fun littleEndianInt(
	bytes: ByteArray,
	at: Int,
): Int =
	(bytes[at].toInt() and 0xff) or
		((bytes[at + 1].toInt() and 0xff) shl 8) or
		((bytes[at + 2].toInt() and 0xff) shl 16) or
		((bytes[at + 3].toInt() and 0xff) shl 24)
