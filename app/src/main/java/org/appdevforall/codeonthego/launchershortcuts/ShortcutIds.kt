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

package org.appdevforall.codeonthego.launchershortcuts

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Opaque ids for the recent-project launcher shortcuts (ADFA-3010, ADFA-7375).
 *
 * A pinned shortcut's id can never be changed, can be read by the launcher and by
 * `adb shell dumpsys shortcut` without root, and outlives a wipe of this app's data. So the id is
 * not the project's path: it is [ID_PREFIX] and a keyed hash of the path, HMAC-SHA256 cut to
 * [HASH_HEX_CHARS] hex characters. The key is random, made once per install and kept in
 * [keyFile] (app-private, not backed up); without it an id cannot be matched to a path.
 *
 * A new key (the file deleted, by a wipe for instance) gives every project a new id. Shortcuts with
 * the old ids then match no listed project and are disabled as missing.
 */
class ShortcutIds(
	private val keyFile: File,
) {
	// Synchronized: the first id may be asked for from more than one thread. A failure is not
	// cached, so the next call tries again.
	private val key: ByteArray by lazy { loadOrCreateKey() }

	fun idOf(location: String): String {
		val mac = Mac.getInstance(ALGORITHM)
		mac.init(SecretKeySpec(key, ALGORITHM))
		val digest = mac.doFinal(location.toByteArray(Charsets.UTF_8))
		return ID_PREFIX + digest.take(HASH_HEX_CHARS / 2).joinToString("") { "%02x".format(it) }
	}

	private fun loadOrCreateKey(): ByteArray {
		if (keyFile.isFile) {
			val existing = keyFile.readBytes()
			if (existing.size == KEY_BYTES) return existing
		}
		val fresh = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
		val dir = keyFile.absoluteFile.parentFile ?: throw IOException("No folder for $keyFile")
		if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create $dir")
		// Written whole, synced to disk, then renamed, so a crash or power loss cannot leave a short or
		// empty key, which would be replaced on the next start and change every pinned id. The publisher
		// is a Koin singleton in the main process, the only one that makes a key; the temp name is still
		// unique so two writers could never share one.
		val tmp = File.createTempFile(keyFile.name, ".tmp", dir)
		try {
			FileOutputStream(tmp).use {
				it.write(fresh)
				it.fd.sync()
			}
		} catch (e: IOException) {
			tmp.delete()
			throw e
		}
		if (!tmp.renameTo(keyFile)) {
			tmp.delete()
			throw IOException("Could not save $keyFile")
		}
		return fresh
	}

	companion object {
		/** Evokes the Code Breaker disguise (ADFA-7375), whose puzzles are famous quotes. */
		const val ID_PREFIX = "quote:"

		/** The key's file name in noBackupFilesDir. ADFA-7375's wipe deletes this path. */
		const val KEY_FILE_NAME = "quote.key"

		private const val ALGORITHM = "HmacSHA256"
		private const val KEY_BYTES = 32
		private const val HASH_HEX_CHARS = 16
	}
}
