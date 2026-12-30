/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.editor.utils

import android.os.StatFs
import android.system.ErrnoException
import android.system.OsConstants
import io.github.rosemoe.sora.text.CharArrayWrapper
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentLockAccessor
import java.io.File
import java.io.IOException
import kotlin.math.floor

/**
 * Utility methods for reading and writing [Content] objects. This class is similar to
 * [ContentIO][io.github.rosemoe.sora.text.ContentIO] but provides ability to track the progress.
 *
 * @author Akash Yadav
 */
object ContentReadWrite {
	/**
	 * Write this [Content] to the given [File].
	 *
	 * Writes IN PLACE - opens [file] directly and truncates + writes sequentially; this is
	 * NOT a temp-file-then-rename swap. A filesystem watcher observing a save from this
	 * method sees the target path itself change, never a sibling temp file (that pattern
	 * is specific to EXTERNAL tools like `sed -i` or `git checkout`).
	 *
	 * Opening the file empties it. So this first checks that the text fits on the disk, and throws an
	 * [IOException] with ENOSPC as its cause if not. The file then keeps its old text.
	 *
	 * @param progressConsumer A function which is invoked to notify about the write progress.
	 */
	@JvmStatic
	fun Content.writeTo(
		file: File,
		progressConsumer: ((Int) -> Unit)? = null,
	) {
		val consumer = discreteProgressConsumer(progressConsumer = progressConsumer)

		checkForParentDir(file)
		checkForSpace(file)

		file.writer().buffered(DEFAULT_BUFFER_SIZE * 2).use { writer ->
			val lastLine = lineCount - 1
			val length = length

			ContentLockAccessor.lock(this, false)
			var totalWrote = 0.0
			try {
				for (lineIdx in 0..lastLine) {
					val line = getLine(lineIdx)
					writer.write(line.backingCharArray, 0, line.length)

					val separatorChars = line.lineSeparator.chars
					writer.write(separatorChars)

					totalWrote += line.length + separatorChars.size
					val saveProgress = (totalWrote / length) * 100
					consumer(floor(saveProgress).toInt())
				}
			} catch (err: IOException) {
				throw RuntimeException(
					"Failed to write editor's content to file: ${file.absolutePath}",
					err,
				)
			} finally {
				ContentLockAccessor.unlock(this, false)
				consumer(100)
			}

			writer.flush()
		}
	}

	/**
	 * Reads this file's content to a new [Content] object.
	 *
	 * @param progressConsumer A function to consume the read progress.
	 */
	@JvmStatic
	fun File.readContent(progressConsumer: ((Int) -> Unit)? = null): Content {
		val consumer = discreteProgressConsumer(progressConsumer = progressConsumer)
		return Content().apply {
			isUndoEnabled = false
			inputStream().use { input ->
				val total = input.available().let { if (it == 0) 1 else it } // avoid divide by 0
				input.reader().use { reader ->
					val buffer = CharArray(DEFAULT_BUFFER_SIZE * 2)
					val wrapper = CharArrayWrapper(buffer, 0)
					var totalRead = 0.0
					var count: Int
					while (true) {
						count = reader.read(buffer)
						if (count == -1) {
							break
						}
						if (count == 0) {
							continue
						}

						totalRead += count

						val progress = floor((totalRead / total) * 100).toInt()

						if (buffer[count - 1] == '\r') {
							val peek = reader.read()
							if (peek == '\n'.code) {
								wrapper.setDataCount(count - 1)
								var line = lineCount - 1
								insert(line, getColumnCount(line), wrapper)

								line = lineCount - 1
								insert(line, getColumnCount(line), "\r\n")
								consumer(progress)
								continue
							} else if (peek != -1) {
								wrapper.setDataCount(count)
								var line = lineCount - 1
								insert(line, getColumnCount(line), wrapper)

								line = lineCount - 1
								insert(line, getColumnCount(line), peek.toChar().toString())
								consumer(progress)
								continue
							}
						}
						wrapper.setDataCount(count)

						val line = lineCount - 1
						insert(line, getColumnCount(line), wrapper)

						consumer(progress)
					}
				}
				isUndoEnabled = true
			}
		}
	}

	@JvmStatic
	private fun discreteProgressConsumer(
		stepSize: Int = 5,
		progressConsumer: ((Int) -> Unit)?,
	): (Int) -> Unit {
		var lastProgress = -1
		val consumer = fun (progress: Int) {
			if (lastProgress == -1 || progress >= 100 || progress - lastProgress >= stepSize) {
				progressConsumer?.invoke(progress)
				lastProgress = progress
			}
		}

		return consumer
	}

	private fun checkForParentDir(file: File) {
		val parent = file.parentFile ?: return

		if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
			throw IOException("The parent directory could not be created for: ${file.absolutePath}")
		}
	}

	private fun Content.checkForSpace(file: File) {
		val parent = file.parentFile ?: return
		// With a size of 0, the free space is not known. A read-only disk can say that it has none. The
		// write itself then tells what is wrong.
		if (parent.totalSpace == 0L || !parent.canWrite()) return
		val blockSize = runCatching { StatFs(parent.path).blockSizeLong }.getOrDefault(0L).coerceAtLeast(MIN_BLOCK_SIZE)
		// The write can use the blocks of the old text again.
		val available = parent.usableSpace + inBlocks(file.length(), blockSize)
		// Counted only when the longest form of the text might not fit.
		if (inBlocks(length * 3L, blockSize) <= available || inBlocks(utf8Length(), blockSize) <= available) return
		throw IOException("Not enough storage space to save ${file.name}", ErrnoException("write", OsConstants.ENOSPC))
	}

	private fun Content.utf8Length(): Long {
		var bytes = 0L
		for (index in 0 until length) {
			val char = this[index]
			bytes +=
				when {
					char.code < 0x80 -> 1

					// Two of these make one character of four bytes.
					char.code < 0x800 || char.isSurrogate() -> 2

					else -> 3
				}
		}
		return bytes
	}

	private fun inBlocks(
		bytes: Long,
		blockSize: Long,
	) = (bytes + blockSize - 1) / blockSize * blockSize

	private const val MIN_BLOCK_SIZE = 4096L
}
