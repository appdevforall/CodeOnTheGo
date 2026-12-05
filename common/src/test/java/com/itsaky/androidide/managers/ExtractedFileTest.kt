package com.itsaky.androidide.managers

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
}
