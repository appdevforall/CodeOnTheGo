package org.appdevforall.codeonthego.lsp.kotlin.payload

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KotlinPayloadFilesTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val stableBytes = "STABLE-PAYLOAD-BYTES-".repeat(200).toByteArray()
	private val volatileBytes = "VOLATILE-PAYLOAD".repeat(50).toByteArray()

	private val dir by lazy { tmp.newFolder("files", "kotlin-payload") }
	private val download by lazy { tmp.newFolder("Download") }
	private val zip by lazy { File(download, "assets-arm64-v8a.zip") }

	private fun files(
		stableKey: String = "aaaa",
		volatileKey: String = "vvvv",
		volatileAsset: () -> InputStream = { ByteArrayInputStream(volatileBytes) },
	) = KotlinPayloadFiles(dir, volatileAsset, stableKey, volatileKey, download, zip)

	private fun writeZip(
		entryName: String,
		bytes: ByteArray = stableBytes,
		method: Int = ZipEntry.STORED,
	) {
		ZipOutputStream(zip.outputStream()).use { out ->
			out.putNextEntry(ZipEntry("documentation.db").apply { setStored(this, ByteArray(3)) })
			out.write(ByteArray(3))
			val entry = ZipEntry(entryName)
			if (method == ZipEntry.STORED) setStored(entry, bytes) else entry.method = ZipEntry.DEFLATED
			out.putNextEntry(entry)
			out.write(bytes)
			out.closeEntry()
		}
	}

	// A stand-in for a built stable part: a jar with a classes.dex.
	private fun jarBytes(entryName: String = "classes.dex"): ByteArray {
		val dex = "DEX".repeat(500).toByteArray()
		val out = ByteArrayOutputStream()
		ZipOutputStream(out).use { zip ->
			zip.putNextEntry(ZipEntry(entryName).apply { setStored(this, dex) })
			zip.write(dex)
			zip.closeEntry()
		}
		return out.toByteArray()
	}

	private fun setStored(
		entry: ZipEntry,
		bytes: ByteArray,
	) {
		entry.method = ZipEntry.STORED
		entry.size = bytes.size.toLong()
		entry.compressedSize = bytes.size.toLong()
		entry.crc = CRC32().apply { update(bytes) }.value
	}

	private fun problemOf(block: () -> Unit): KotlinPayloadProblem =
		assertThrows(KotlinPayloadProblemException::class.java) { block() }.problem

	private fun payloadFiles() = dir.listFiles()!!.filter { it.name.startsWith(KotlinPayloadFiles.PREFIX) }.map { it.name }

	private fun isReadOnly(file: File): Boolean {
		val perms = Files.getPosixFilePermissions(file.toPath())
		return PosixFilePermission.OWNER_WRITE !in perms &&
			PosixFilePermission.GROUP_WRITE !in perms &&
			PosixFilePermission.OTHERS_WRITE !in perms
	}

	@Test
	fun `a matching zip entry installs read-only and a second install copies nothing`() {
		writeZip("kotlin-payload-stable-aaaa.jar")

		val first = files().install()

		assertThat(first.stable.readBytes()).isEqualTo(stableBytes)
		assertThat(isReadOnly(first.stable)).isTrue()
		assertThat(isReadOnly(first.volatile)).isTrue()
		assertThat(first.copied).containsExactly("kotlin-payload-volatile-vvvv.jar", "kotlin-payload-stable-aaaa.jar")

		val second = files().install()

		assertThat(second.copied).isEmpty()
	}

	@Test
	fun `a file in Download wins over the zip`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		val pushed = jarBytes()
		File(download, "kotlin-payload-stable-aaaa.jar").writeBytes(pushed)

		val installed = files().install()

		assertThat(installed.stable.readBytes()).isEqualTo(pushed)
	}

	@Test
	fun `a pushed file cut short, corrupt or without a dex fails the copy and leaves no file`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		val whole = jarBytes()
		val corrupt = whole.copyOf().also { it[60] = (it[60] + 1).toByte() }
		val noDex = jarBytes(entryName = "other.dex")
		val pushed = File(download, "kotlin-payload-stable-aaaa.jar")

		for (bytes in listOf(whole.copyOf(whole.size / 2), corrupt, noDex)) {
			pushed.writeBytes(bytes)

			assertThat(problemOf { files().install() }).isInstanceOf(KotlinPayloadProblem.CopyFailed::class.java)
			assertThat(payloadFiles().filter { it.startsWith(KotlinPayloadFiles.PREFIX_STABLE) }).isEmpty()
		}
	}

	@Test
	fun `an entry under another key is a mismatch and installs no stable part`() {
		writeZip("kotlin-payload-stable-bbbb.jar")

		val problem = problemOf { files().install() }

		assertThat(problem).isEqualTo(KotlinPayloadProblem.Mismatch("kotlin-payload-stable-bbbb.jar"))
		assertThat(payloadFiles().filter { it.startsWith(KotlinPayloadFiles.PREFIX_STABLE) }).isEmpty()
	}

	@Test
	fun `no zip and no pushed file is missing`() {
		assertThat(problemOf { files().install() }).isEqualTo(KotlinPayloadProblem.Missing)
	}

	@Test
	fun `a flipped data byte under an intact header CRC fails the copy and leaves no file`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		val bytes = zip.readBytes()
		val at = String(bytes, Charsets.ISO_8859_1).indexOf("STABLE-PAYLOAD-BYTES-")
		check(at > 0)
		bytes[at + 3] = (bytes[at + 3].toInt() xor 0x20).toByte()
		zip.writeBytes(bytes)

		val problem = problemOf { files().install() }

		assertThat(problem).isInstanceOf(KotlinPayloadProblem.CopyFailed::class.java)
		assertThat(payloadFiles().filter { it.contains("stable") }).isEmpty()
	}

	@Test
	fun `an entry shorter than its recorded size fails the copy and leaves no file`() {
		writeZip("kotlin-payload-stable-aaaa.jar", method = ZipEntry.DEFLATED)
		// Raise the central directory's uncompressed size: the entry then delivers fewer bytes
		// than recorded, with a matching CRC, as a zip cut short and repaired would.
		val bytes = zip.readBytes()
		val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		var cd = -1
		for (i in bytes.size - 4 downTo 0) {
			if (buffer.getInt(i) == 0x02014b50) {
				val nameLength = buffer.getShort(i + 28).toInt()
				val name = String(bytes, i + 46, nameLength)
				if (name == "kotlin-payload-stable-aaaa.jar") {
					cd = i
					break
				}
			}
		}
		check(cd >= 0)
		buffer.putInt(cd + 24, buffer.getInt(cd + 24) + 10)
		zip.writeBytes(bytes)

		val problem = problemOf { files().install() }

		assertThat(problem).isInstanceOf(KotlinPayloadProblem.CopyFailed::class.java)
		assertThat(payloadFiles().filter { it.contains("stable") }).isEmpty()
	}

	@Test
	fun `the volatile part copies from the asset and a failing asset stream fails the copy`() {
		writeZip("kotlin-payload-stable-aaaa.jar")

		val installed = files().install()
		assertThat(installed.volatile.readBytes()).isEqualTo(volatileBytes)

		val failing = {
			object : InputStream() {
				private var left = 10

				override fun read(): Int = if (left-- > 0) 'x'.code else throw IOException("asset cut short")
			}
		}
		val problem = problemOf { files(volatileKey = "wwww", volatileAsset = failing).install() }

		assertThat(problem).isInstanceOf(KotlinPayloadProblem.CopyFailed::class.java)
		assertThat(payloadFiles()).doesNotContain("kotlin-payload-volatile-wwww.jar")
		assertThat(payloadFiles()).doesNotContain("kotlin-payload-volatile-wwww.jar.tmp")
	}

	@Test
	fun `installing a new key deletes the old parts and their oat output`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		files().install()
		val oat = File(dir, "oat/arm64").apply { mkdirs() }
		File(oat, "kotlin-payload-stable-aaaa.odex").writeText("old")
		File(oat, "kotlin-payload-stable-cccc.odex").writeText("new")

		writeZip("kotlin-payload-stable-cccc.jar")
		files(stableKey = "cccc", volatileKey = "xxxx").install()

		assertThat(payloadFiles()).containsExactly("kotlin-payload-stable-cccc.jar", "kotlin-payload-volatile-xxxx.jar")
		assertThat(oat.list()!!.toList()).containsExactly("kotlin-payload-stable-cccc.odex")
	}

	@Test
	fun `a read-only tmp file left by a killed copy does not fail the next install`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		File(dir, "kotlin-payload-stable-aaaa.jar.tmp").apply {
			writeText("partial")
			setReadOnly()
		}

		val installed = files().install()

		assertThat(installed.stable.readBytes()).isEqualTo(stableBytes)
		assertThat(payloadFiles()).containsExactly("kotlin-payload-volatile-vvvv.jar", "kotlin-payload-stable-aaaa.jar")
	}

	@Test
	fun `discard deletes both installed parts`() {
		writeZip("kotlin-payload-stable-aaaa.jar")
		val files = files()
		files.install()

		files.discard()

		assertThat(payloadFiles()).isEmpty()
	}
}
