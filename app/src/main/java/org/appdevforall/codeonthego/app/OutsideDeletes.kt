package org.appdevforall.codeonthego.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * What the IDE is deleting outside the projects folder for Instant Wipe (ADFA-6510): a clone turning it on
 * stopped, or the projects the user chose to delete. Listed on disk while the delete runs: a hide or a wipe
 * ends the IDE at once, and the next wipe then deletes the rest ([AppWipeService.plan]), which it would
 * otherwise never reach. Turning Instant Wipe off clears the list: what is left is the user's again.
 */
object OutsideDeletes {
	// Not a line break: a folder's name may hold one, and the pieces would name other folders for the wipe.
	private const val SEPARATOR = '\u0000'

	/** The list, beside the wipe marker: kept from backups, and deleted once it is empty. */
	internal fun file(context: Context): File = File(context.noBackupFilesDir, "outside-deletes")

	/** Runs [delete] with [targets] on the list, and takes them off once it returns; one that throws leaves them. */
	fun <T> during(
		context: Context,
		targets: List<File>,
		delete: () -> T,
	): T {
		update(context) { it + targets.map { file -> file.absolutePath } }
		val result = delete()
		update(context) { list -> targets.fold(list) { left, file -> left - file.absolutePath } }
		return result
	}

	/** What deletes the IDE did not live to end left behind. Never throws. */
	fun pending(context: Context): List<File> =
		runCatching {
			file(context)
				.takeIf { it.exists() }
				?.readText()
				?.split(SEPARATOR)
				.orEmpty()
				.filter { it.isNotEmpty() }
				.map(::File)
		}.getOrDefault(emptyList())

	fun clear(context: Context) {
		update(context) { emptyList() }
	}

	/** After a wipe: takes off the folders it deleted. One that survived stays, for the next wipe. Never throws. */
	fun dropGone(context: Context) {
		update(context) { list -> list.filter { Files.exists(File(it).toPath(), LinkOption.NOFOLLOW_LINKS) } }
	}

	// Whole or not at all, written aside and renamed over the list: a path cut short would name another
	// folder, and the wipe would delete it.
	@Synchronized
	private fun update(
		context: Context,
		change: (List<String>) -> List<String>,
	) {
		runCatching {
			val list = change(pending(context).map { it.path })
			val target = file(context)
			// Empty, it goes: a list of nothing still tells that the feature ran.
			if (list.isEmpty()) {
				Files.deleteIfExists(target.toPath())
				return@runCatching
			}
			val written = File(target.path + ".new")
			FileOutputStream(written).use { out ->
				out.write(list.joinToString(SEPARATOR.toString()).toByteArray())
				out.fd.sync()
			}
			Files.move(written.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		}
	}
}
