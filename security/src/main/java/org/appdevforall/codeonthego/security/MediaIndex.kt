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

package org.appdevforall.codeonthego.security

import android.content.ContentResolver
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.nio.file.Files

/**
 * Deletes through shared storage's index, MediaStore, what it holds under a folder (ADFA-6510).
 *
 * From Android 11 each file the app deletes on shared storage takes a round trip through Android's
 * storage layer (FUSE), about 70 a second; MediaStore deletes the files it indexes several times faster,
 * in one call. The app's own deletes also leave their index entries behind: an app with all-files
 * access that targets Android 10 or lower makes the storage layer skip MediaStore's database, so the
 * paths and names of the user's files stayed in the index after a wipe. A second call, after the
 * file-by-file delete, drops those.
 */
object MediaIndex {
	// Asked at each call, not when the object is set up: one that cannot be would throw out of [delete].
	private fun files(): Uri = MediaStore.Files.getContentUri("external")

	// MediaStore.MediaColumns.DATA, deprecated for reads; the delete still matches on it.
	private const val UNDER = "(_data = ? OR _data LIKE ? ESCAPE '\\')"

	// What is under the folder, not the folder's own entry.
	private const val BELOW = "_data LIKE ? ESCAPE '\\'"

	// Gradle's output goes in the second call: it is the biggest part and the least the user's.
	private const val NOT_CACHE = "_data NOT LIKE '%/build/%' AND _data NOT LIKE '%/.gradle/%'"

	/**
	 * Deletes [root] and what MediaStore indexes under it, the user's files first, then, with [caches],
	 * Gradle's output. With [keepRoot], [root]'s own entry stays: MediaStore can delete a folder with its
	 * entry, and a folder the app emptied but did not delete is the user's. A [root] that is a symbolic
	 * link is left alone: no delete of the app's follows a link ([SecureShredder] removes the link only),
	 * and its canonical path would name what it points to. Never throws.
	 */
	fun delete(
		resolver: ContentResolver,
		root: File,
		caches: Boolean = true,
		keepRoot: Boolean = false,
	) {
		if (runCatching { Files.isSymbolicLink(root.toPath()) }.getOrDefault(true)) return
		val files = runCatching { files() }.getOrNull() ?: return
		val both = runCatching { selectionArgs(root) }.getOrNull() ?: return
		val (chosen, args) = if (keepRoot) selectionsBelow to arrayOf(both[1]) else selections to both
		(if (caches) chosen else chosen.take(1)).forEach { selection -> runCatching { resolver.delete(files, selection, args) } }
	}

	/** The selection's arguments: [root]'s path as MediaStore spells it (/storage/emulated/0, not /sdcard). */
	internal fun selectionArgs(root: File): Array<String> {
		val path = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
		return arrayOf(path, escape(path) + "/%")
	}

	/** The selections [delete] runs, in order, for a test to run on a database of its own. */
	internal val selections = listOf("$UNDER AND $NOT_CACHE", UNDER)

	/** [selections] for [delete] with keepRoot: they take the second of [selectionArgs] alone. */
	internal val selectionsBelow = listOf("$BELOW AND $NOT_CACHE", BELOW)

	// A path's own _ and % would match any character.
	private fun escape(path: String) = path.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
