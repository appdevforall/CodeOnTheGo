package org.appdevforall.codeonthego.lsp.kotlin.payload

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Installs the two files a debug build loads the Kotlin compiler from (ADFA-7712, ADR 0020): the
 * stable part, from a pushed file in [downloadDir] or else the entry of the same name in
 * [assetsZip], and the volatile part, from the APK asset [volatileAsset]. Both go under [dir],
 * which should be in filesDir: an app update wipes codeCacheDir.
 *
 * A file under its final name is always complete and checked: each copy is written to a .tmp
 * file, synced, checked, made read-only (Android 14 refuses writable dex) and renamed.
 *
 * Call only before a loader for these files exists in the process: [install] deletes every other
 * payload file and its oat output.
 */
class KotlinPayloadFiles(
	private val dir: File,
	private val volatileAsset: () -> InputStream,
	private val stableKey: String,
	private val volatileKey: String,
	private val downloadDir: File,
	private val assetsZip: File,
) {
	/** The installed parts, and the names of the ones this call copied. */
	data class Installed(
		val stable: File,
		val volatile: File,
		val copied: List<String>,
	)

	val stableName: String get() = "$PREFIX_STABLE$stableKey.jar"
	val volatileName: String get() = "$PREFIX_VOLATILE$volatileKey.jar"

	/** Throws [KotlinPayloadProblemException] with Missing, Mismatch or CopyFailed. */
	fun install(): Installed {
		dir.mkdirs()
		val stable = File(dir, stableName)
		val volatile = File(dir, volatileName)
		val copied = mutableListOf<String>()

		if (!volatile.isFile) {
			copyChecked(volatile, expectedCrc = null, expectedSize = null) { volatileAsset() }
			copied += volatile.name
		}

		if (!stable.isFile) {
			installStable(stable)
			copied += stable.name
		}

		deleteOthers(keep = setOf(stable.name, volatile.name))
		return Installed(stable, volatile, copied)
	}

	/** Deletes both installed parts and any partial copy; the next [install] copies them again. */
	fun discard() {
		dir.listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach { it.forceDelete() }
	}

	private fun installStable(target: File) {
		val pushed = File(downloadDir, stableName)
		if (pushed.isFile) {
			copyChecked(target, expectedCrc = null, expectedSize = null) { pushed.inputStream() }
			return
		}

		if (!assetsZip.isFile) throw KotlinPayloadProblemException(KotlinPayloadProblem.Missing)

		val zip =
			try {
				ZipFile(assetsZip)
			} catch (e: IOException) {
				throw KotlinPayloadProblemException(KotlinPayloadProblem.CopyFailed(e))
			}
		zip.use {
			val entry = zip.getEntry(stableName)
			if (entry == null) {
				val other =
					zip
						.entries()
						.asSequence()
						.map { it.name }
						.firstOrNull { it.startsWith(PREFIX_STABLE) }
				val problem = other?.let { KotlinPayloadProblem.Mismatch(it) } ?: KotlinPayloadProblem.Missing
				throw KotlinPayloadProblemException(problem)
			}
			// ZipFile.getInputStream checks neither the CRC nor the size, so a corrupt or short
			// entry would otherwise install and fail only at load.
			copyChecked(target, expectedCrc = entry.crc, expectedSize = entry.size) { zip.getInputStream(entry) }
		}
	}

	private fun copyChecked(
		target: File,
		expectedCrc: Long?,
		expectedSize: Long?,
		open: () -> InputStream,
	) {
		val tmp = File(dir, target.name + ".tmp")
		try {
			// A process killed between setReadOnly and renameTo leaves a read-only .tmp behind.
			tmp.forceDelete()
			val crc = CRC32()
			var count = 0L
			FileOutputStream(tmp).use { out ->
				open().use { input ->
					val buffer = ByteArray(BUFFER_SIZE)
					while (true) {
						val read = input.read(buffer)
						if (read < 0) break
						crc.update(buffer, 0, read)
						out.write(buffer, 0, read)
						count += read
					}
				}
				out.fd.sync()
			}
			if (expectedSize != null && expectedSize >= 0 && count != expectedSize) {
				throw IOException("${target.name}: copied $count bytes, the zip entry has $expectedSize")
			}
			if (expectedCrc != null && expectedCrc >= 0 && crc.value != expectedCrc) {
				throw IOException("${target.name}: CRC ${crc.value.toString(16)}, the zip entry has ${expectedCrc.toString(16)}")
			}
			if (!tmp.setReadOnly()) throw IOException("could not make ${tmp.name} read-only")
			if (!tmp.renameTo(target)) throw IOException("could not rename ${tmp.name} to ${target.name}")
		} catch (e: Exception) {
			tmp.forceDelete()
			throw KotlinPayloadProblemException(KotlinPayloadProblem.CopyFailed(e))
		}
	}

	private fun deleteOthers(keep: Set<String>) {
		dir.listFiles()?.forEach { file ->
			if (file.name.startsWith(PREFIX) && file.name !in keep) file.forceDelete()
		}
		// DexClassLoader writes its oat output under <dir>/oat/<isa>/, named after each part.
		val keepStems = keep.map { it.removeSuffix(".jar") }
		File(dir, "oat").walkBottomUp().forEach { file ->
			if (file.isFile && file.name.startsWith(PREFIX) && keepStems.none { file.name.startsWith("$it.") }) {
				file.forceDelete()
			}
		}
	}

	private fun File.forceDelete() {
		setWritable(true)
		delete()
	}

	companion object {
		const val PREFIX = "kotlin-payload-"
		const val PREFIX_STABLE = "${PREFIX}stable-"
		const val PREFIX_VOLATILE = "${PREFIX}volatile-"
		private const val BUFFER_SIZE = 64 * 1024
	}
}
