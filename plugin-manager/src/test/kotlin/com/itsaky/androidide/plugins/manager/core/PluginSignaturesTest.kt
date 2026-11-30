package com.itsaky.androidide.plugins.manager.core

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A plugin file may replace the installed copy only when both come from the same signer. A
 * locally built plugin is unsigned, and was refused over its own unsigned copy (ADFA-7217).
 */
class PluginSignaturesTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val signerA = SignatureRead.Signed(byteArrayOf(1, 2, 3))
	private val signerB = SignatureRead.Signed(byteArrayOf(4, 5, 6))
	private val unsigned = SignatureRead.Unsigned
	private val unreadable = SignatureRead.Unreadable

	@Test
	fun anUnsignedFileMayReplaceAnUnsignedCopy() {
		assertThat(compareSignatures(unsigned, unsigned)).isEqualTo(SignatureComparison.BOTH_UNSIGNED)
		assertThat(compareSignatures(unsigned, unsigned).allowsReplace).isTrue()
	}

	@Test
	fun anUnsignedFileMayNotReplaceASignedCopy() {
		assertThat(compareSignatures(unsigned, signerA)).isEqualTo(SignatureComparison.ONE_UNSIGNED)
		assertThat(compareSignatures(unsigned, signerA).allowsReplace).isFalse()
	}

	@Test
	fun aSignedFileMayNotReplaceAnUnsignedCopy() {
		assertThat(compareSignatures(signerA, unsigned)).isEqualTo(SignatureComparison.ONE_UNSIGNED)
		assertThat(compareSignatures(signerA, unsigned).allowsReplace).isFalse()
	}

	@Test
	fun aFileFromAnotherSignerMayNotReplaceTheCopy() {
		assertThat(compareSignatures(signerA, signerB)).isEqualTo(SignatureComparison.DIFFERENT)
		assertThat(compareSignatures(signerA, signerB).allowsReplace).isFalse()
	}

	@Test
	fun aFileFromTheSameSignerMayReplaceTheCopy() {
		// Equal content in distinct arrays: the hashes are compared by content, not identity.
		val sameAsA = SignatureRead.Signed(signerA.hash.copyOf())
		assertThat(compareSignatures(signerA, sameAsA)).isEqualTo(SignatureComparison.SAME)
		assertThat(compareSignatures(signerA, sameAsA).allowsReplace).isTrue()
	}

	@Test
	fun anUnreadableSignatureOnEitherSideIsRefused() {
		// An installed copy whose signature can't be read may be signed: an unsigned file must not
		// replace it as if both were unsigned (CodeRabbit on #2336).
		for ((incoming, existing) in listOf(
			unsigned to unreadable,
			unreadable to unsigned,
			signerA to unreadable,
			unreadable to signerA,
			unreadable to unreadable,
		)) {
			assertThat(compareSignatures(incoming, existing)).isEqualTo(SignatureComparison.UNREADABLE)
			assertThat(compareSignatures(incoming, existing).allowsReplace).isFalse()
		}
	}

	@Test
	fun aNullHashForAFileWithNoSignatureDataIsUnsigned() {
		val file = zipFile("plain.cgp", "AndroidManifest.xml", "classes.dex", "META-INF/MANIFEST.MF")
		assertThat(hasSignatureData(file)).isFalse()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unsigned)
	}

	@Test
	fun aNullHashForAFileWithAV1SignatureIsUnreadable() {
		val file = zipFile("v1.cgp", "AndroidManifest.xml", "META-INF/MANIFEST.MF", "META-INF/CERT.SF", "META-INF/CERT.RSA")
		assertThat(hasSignatureData(file)).isTrue()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unreadable)
	}

	@Test
	fun aNullHashForAFileWithAnApkSigningBlockIsUnreadable() {
		val file = withSigningBlock(zipFile("v2.cgp", "AndroidManifest.xml", "classes.dex"))
		assertThat(hasSignatureData(file)).isTrue()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unreadable)
	}

	@Test
	fun aNullHashForAFileThatIsNoZipIsUnreadable() {
		val file = tmp.newFile("garbage.cgp").apply { writeBytes(ByteArray(200) { it.toByte() }) }
		assertThat(hasSignatureData(file)).isNull()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unreadable)
	}

	@Test
	fun aHashIsSignedWhateverTheFileHolds() {
		val file = zipFile("signed.cgp", "AndroidManifest.xml")
		val read = readSignature(byteArrayOf(9), file)
		assertThat(read).isInstanceOf(SignatureRead.Signed::class.java)
		assertThat((read as SignatureRead.Signed).hash).isEqualTo(byteArrayOf(9))
	}

	private fun zipFile(
		name: String,
		vararg entries: String,
	): File {
		val file = tmp.newFile(name)
		ZipOutputStream(file.outputStream()).use { zip ->
			for (entry in entries) {
				zip.putNextEntry(ZipEntry(entry))
				zip.write(entry.toByteArray())
				zip.closeEntry()
			}
		}
		return file
	}

	/**
	 * Inserts a block ending in the APK Signing Block magic just before the central directory, and
	 * moves the end record's central directory offset past it, as an APK signer does.
	 */
	private fun withSigningBlock(file: File): File {
		val bytes = file.readBytes()
		var eocd = bytes.size - 22
		while (le32(bytes, eocd) != 0x06054b50) eocd--
		val centralDirectory = le32(bytes, eocd + 16)
		val block =
			ByteArrayOutputStream()
				.apply {
					write(ByteArray(16))
					write("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
				}.toByteArray()
		val out = ByteArrayOutputStream()
		out.write(bytes, 0, centralDirectory)
		out.write(block)
		out.write(bytes, centralDirectory, bytes.size - centralDirectory)
		val result = out.toByteArray()
		val newEocd = eocd + block.size
		val moved = centralDirectory + block.size
		for (i in 0 until 4) result[newEocd + 16 + i] = (moved shr (8 * i)).toByte()
		file.writeBytes(result)
		return file
	}

	private fun le32(
		bytes: ByteArray,
		at: Int,
	): Int =
		(bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
			((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)
}
