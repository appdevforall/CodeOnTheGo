package org.appdevforall.codeonthego.plugins.manager.core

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
	fun aNullHashForAFileWithANestedV1SignatureIsUnreadable() {
		// Android's v1 verifier also reads META-INF/x/CERT.SF with META-INF/x/CERT.RSA (review on #2336).
		val file = zipFile("nested.cgp", "AndroidManifest.xml", "META-INF/sub/CERT.SF", "META-INF/sub/CERT.RSA")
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
	fun aRecordLikeRunInAZipCommentIsSkipped() {
		// The comment holds a fake end record naming a ZIP64 offset, then 4 more bytes, so only the
		// real record's comment length reaches the end of the file.
		val fake = ByteArray(22)
		byteArrayOf(0x50, 0x4b, 0x05, 0x06).copyInto(fake)
		for (i in 16 until 20) fake[i] = 0xff.toByte()
		val file = withComment(zipFile("comment.cgp", "AndroidManifest.xml"), fake + "tail".toByteArray())
		assertThat(hasSignatureData(file)).isFalse()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unsigned)
	}

	@Test
	fun aZip64OffsetIsUnreadable() {
		val file = zipFile("zip64.cgp", "AndroidManifest.xml")
		val bytes = file.readBytes()
		val eocd = endRecord(bytes)
		for (i in 16 until 20) bytes[eocd + i] = 0xff.toByte()
		file.writeBytes(bytes)
		assertThat(hasSignatureData(file)).isNull()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unreadable)
	}

	@Test
	fun aWrongCentralDirectoryOffsetIsUnreadable() {
		// ZipFile still lists the entries (it finds the directory by its size), but the offset no
		// longer ends at the end record, which Android rejects (CodeRabbit on #2336).
		val file = zipFile("offset.cgp", "AndroidManifest.xml", "classes.dex")
		val bytes = file.readBytes()
		val eocd = endRecord(bytes)
		for (i in 16 until 20) bytes[eocd + i] = 0
		file.writeBytes(bytes)
		assertThat(hasSignatureData(file)).isNull()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unreadable)
	}

	@Test
	fun anEmptyArchiveIsUnsigned() {
		// Only an end record: offset 0 and size 0 end where it starts.
		val file = tmp.newFile("empty.cgp").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x05, 0x06) + ByteArray(18)) }
		assertThat(hasSignatureData(file)).isFalse()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unsigned)
	}

	@Test
	fun aSigningBlockNotRightBeforeTheCentralDirectoryIsNotOne() {
		// Android looks for the block only just before the central directory, so neither does this.
		val file = withSigningBlock(zipFile("gap.cgp", "AndroidManifest.xml"), gap = 8)
		assertThat(hasSignatureData(file)).isFalse()
		assertThat(readSignature(null, file)).isEqualTo(SignatureRead.Unsigned)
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
	private fun withSigningBlock(
		file: File,
		gap: Int = 0,
	): File {
		val bytes = file.readBytes()
		val eocd = endRecord(bytes)
		val centralDirectory = le32(bytes, eocd + 16)
		val block =
			ByteArrayOutputStream()
				.apply {
					write(ByteArray(16))
					write("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
					write(ByteArray(gap))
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

	/** Replaces the (empty) archive comment with [comment], as a ZIP writer would store it. */
	private fun withComment(
		file: File,
		comment: ByteArray,
	): File {
		val bytes = file.readBytes()
		val eocd = endRecord(bytes)
		bytes[eocd + 20] = comment.size.toByte()
		bytes[eocd + 21] = (comment.size shr 8).toByte()
		file.writeBytes(bytes + comment)
		return file
	}

	private fun endRecord(bytes: ByteArray): Int {
		var eocd = bytes.size - 22
		while (le32(bytes, eocd) != 0x06054b50) eocd--
		return eocd
	}

	private fun le32(
		bytes: ByteArray,
		at: Int,
	): Int =
		(bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
			((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)
}
