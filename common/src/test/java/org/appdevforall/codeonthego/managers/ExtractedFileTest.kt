package org.appdevforall.codeonthego.managers

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Pins the [ExtractedFile] contract behind ADFA-7438: write only when the file is missing or
 * differs from the asset, never leave a `.part` behind, and never let a reader see a missing
 * or partial file while the replacement is written.
 */
class ExtractedFileTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private fun target(): File = File(tempFolder.root, "cogo-plugin.jar")

	private fun partFile(): File = File(tempFolder.root, "cogo-plugin.jar.part")

	private fun bytes(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

	/** A fake APK asset that counts how often it is opened. */
	private class Source(
		var content: ByteArray,
	) : ExtractedFile.AssetSource {
		var opens = 0

		override fun open(): InputStream {
			opens++
			return ByteArrayInputStream(content)
		}
	}

	@Test
	fun `first start creates the file with the asset bytes and leaves no temp file`() {
		val asset = bytes(40_000)
		val source = Source(asset)

		val ok = ExtractedFile.syncIfChanged(source, target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
		assertThat(partFile().exists()).isFalse()
	}

	@Test
	fun `first start creates a missing parent directory`() {
		val asset = bytes(100)
		val nested = File(tempFolder.root, "a/b/init.gradle")

		val ok = ExtractedFile.syncIfChanged(Source(asset), nested)

		assertThat(ok).isTrue()
		assertThat(nested.readBytes()).isEqualTo(asset)
	}

	@Test
	fun `restart with nothing changed does not write the file`() {
		val asset = bytes(40_000)
		target().writeBytes(asset)
		val oldTime = 1_000_000_000_000L
		assertThat(target().setLastModified(oldTime)).isTrue()
		val source = Source(asset)

		val ok = ExtractedFile.syncIfChanged(source, target())

		assertThat(ok).isTrue()
		assertThat(target().lastModified()).isEqualTo(oldTime)
		assertThat(target().readBytes()).isEqualTo(asset)
		assertThat(partFile().exists()).isFalse()
		// One open for the comparison; a write would open the asset a second time.
		assertThat(source.opens).isEqualTo(1)
	}

	@Test
	fun `an app update with different asset bytes rewrites the file`() {
		target().writeBytes(bytes(40_000))
		val newAsset = bytes(50_000).reversedArray()

		val ok = ExtractedFile.syncIfChanged(Source(newAsset), target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(newAsset)
		assertThat(partFile().exists()).isFalse()
	}

	@Test
	fun `a truncated file is rewritten`() {
		val asset = bytes(40_000)
		target().writeBytes(asset.copyOf(10_000))

		val ok = ExtractedFile.syncIfChanged(Source(asset), target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
	}

	@Test
	fun `a file that is the asset plus extra bytes is rewritten`() {
		val asset = bytes(40_000)
		target().writeBytes(asset + byteArrayOf(1, 2, 3))

		val ok = ExtractedFile.syncIfChanged(Source(asset), target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
	}

	@Test
	fun `a same-length file with one flipped byte is rewritten`() {
		val asset = bytes(40_000)
		val damaged = asset.copyOf()
		damaged[39_999] = (damaged[39_999] + 1).toByte()
		target().writeBytes(damaged)

		val ok = ExtractedFile.syncIfChanged(Source(asset), target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
	}

	@Test
	fun `a reader sees only the old complete file while the replacement is written`() {
		val old = bytes(1_000)
		val newAsset = bytes(100_000).reversedArray()
		target().writeBytes(old)
		var seenByReader: ByteArray? = null
		var partExistedDuringWrite = false
		var opens = 0
		val source =
			ExtractedFile.AssetSource {
				opens++
				if (opens == 1) {
					// The comparison pass.
					ByteArrayInputStream(newAsset)
				} else {
					// The write pass: look at the target when half the bytes are copied.
					object : ByteArrayInputStream(newAsset) {
						override fun read(
							b: ByteArray,
							off: Int,
							len: Int,
						): Int {
							val n = super.read(b, off, len)
							if (seenByReader == null && pos > newAsset.size / 2) {
								seenByReader = target().readBytes()
								partExistedDuringWrite = partFile().exists()
							}
							return n
						}
					}
				}
			}

		val ok = ExtractedFile.syncIfChanged(source, target())

		assertThat(ok).isTrue()
		assertThat(seenByReader).isEqualTo(old)
		assertThat(partExistedDuringWrite).isTrue()
		assertThat(target().readBytes()).isEqualTo(newAsset)
		assertThat(partFile().exists()).isFalse()
	}

	@Test
	fun `a source that cannot be opened keeps the old file and leaves no temp file`() {
		val old = bytes(1_000)
		target().writeBytes(old)

		val ok = ExtractedFile.syncIfChanged({ throw IOException("no asset") }, target())

		assertThat(ok).isFalse()
		assertThat(target().readBytes()).isEqualTo(old)
		assertThat(partFile().exists()).isFalse()
	}

	@Test
	fun `a source that fails half way keeps the old file and leaves no temp file`() {
		val old = bytes(1_000)
		target().writeBytes(old)
		val failing =
			ExtractedFile.AssetSource {
				object : InputStream() {
					private var sentOne = false

					override fun read(): Int = throw IOException("boom")

					override fun read(
						b: ByteArray,
						off: Int,
						len: Int,
					): Int {
						if (!sentOne) {
							sentOne = true
							b[off] = 7
							return 1
						}
						throw IOException("boom")
					}
				}
			}

		val ok = ExtractedFile.syncIfChanged(failing, target())

		assertThat(ok).isFalse()
		assertThat(target().readBytes()).isEqualTo(old)
		assertThat(partFile().exists()).isFalse()
	}

	@Test
	fun `a failed rename reports false and leaves no temp file`() {
		// A non-empty directory at the target makes File.renameTo fail on POSIX.
		val blocked = target()
		blocked.mkdirs()
		File(blocked, "occupant").writeText("x")

		val ok = ExtractedFile.syncIfChanged(Source(bytes(100)), blocked)

		assertThat(ok).isFalse()
		assertThat(File(blocked, "occupant").readText()).isEqualTo("x")
		assertThat(partFile().exists()).isFalse()
	}

	/** An asset stream that returns 1 to 7 bytes per read, as an inflating asset stream may. */
	private class TrickleStream(
		private val data: ByteArray,
	) : InputStream() {
		private var pos = 0
		private var step = 0

		override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1

		override fun read(
			b: ByteArray,
			off: Int,
			len: Int,
		): Int {
			if (len == 0) return 0
			if (pos >= data.size) return -1
			step = step % 7 + 1
			val n = minOf(step, len, data.size - pos)
			System.arraycopy(data, pos, b, off, n)
			pos += n
			return n
		}
	}

	@Test
	fun `an asset that returns a few bytes per read compares equal and is not rewritten`() {
		val asset = bytes(40_000)
		target().writeBytes(asset)
		val oldTime = 1_000_000_000_000L
		assertThat(target().setLastModified(oldTime)).isTrue()
		var opens = 0
		val source =
			ExtractedFile.AssetSource {
				opens++
				TrickleStream(asset)
			}

		val ok = ExtractedFile.syncIfChanged(source, target())

		assertThat(ok).isTrue()
		assertThat(opens).isEqualTo(1)
		assertThat(target().lastModified()).isEqualTo(oldTime)
	}

	@Test
	fun `an asset that returns a few bytes per read is written in full`() {
		val asset = bytes(40_000)
		target().writeBytes(asset.copyOf(39_999))

		val ok = ExtractedFile.syncIfChanged({ TrickleStream(asset) }, target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
	}

	@Test
	fun `files of exactly one and two buffers, and an empty file, compare equal and are not rewritten`() {
		for (size in listOf(0, 16_384, 32_768)) {
			val asset = bytes(size)
			target().writeBytes(asset)
			val oldTime = 1_000_000_000_000L
			assertThat(target().setLastModified(oldTime)).isTrue()
			val source = Source(asset)

			val ok = ExtractedFile.syncIfChanged(source, target())

			assertThat(ok).isTrue()
			assertThat(source.opens).isEqualTo(1)
			assertThat(target().lastModified()).isEqualTo(oldTime)
		}
	}

	@Test
	fun `a file one byte shorter or longer than a whole buffer is rewritten`() {
		val asset = bytes(16_384)
		for (onDisk in listOf(bytes(16_383), bytes(16_385))) {
			target().writeBytes(onDisk)

			val ok = ExtractedFile.syncIfChanged(Source(asset), target())

			assertThat(ok).isTrue()
			assertThat(target().readBytes()).isEqualTo(asset)
		}
	}

	@Test
	fun `a stale temp file left by a killed process is replaced and removed`() {
		partFile().writeBytes(byteArrayOf(9, 9, 9))
		val asset = bytes(1_000)

		val ok = ExtractedFile.syncIfChanged(Source(asset), target())

		assertThat(ok).isTrue()
		assertThat(target().readBytes()).isEqualTo(asset)
		assertThat(partFile().exists()).isFalse()
	}
}
