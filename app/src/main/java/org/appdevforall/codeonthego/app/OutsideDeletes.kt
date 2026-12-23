package org.appdevforall.codeonthego.app

import android.content.Context
import org.appdevforall.codeonthego.security.MediaIndex
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * What the IDE is deleting outside the projects folder for Instant Wipe (ADFA-6510): a clone turning it on
 * stopped, or the projects the user chose to delete. Listed on disk while the delete runs: a hide or a wipe
 * ends the IDE at once, and the next wipe then deletes the rest ([AppWipeService.plan]), which it would
 * otherwise never reach. A folder a delete leaves stays listed for the next wipe. Turning Instant Wipe off
 * clears the list: what is left is the user's again.
 */
object OutsideDeletes {
	// Not a line break: a folder's name may hold one, and the pieces would name other folders for the wipe.
	private const val SEPARATOR = '\u0000'

	/** The list, beside the wipe marker: kept from backups, and deleted once it is empty. */
	internal fun file(context: Context): File = File(context.noBackupFilesDir, "outside-deletes")

	/**
	 * Runs [delete] with [targets] on the list, has shared storage's index drop what it held under them
	 * ([MediaIndex]: the app's own deletes leave it there), and takes off those now gone or empty: a clone
	 * into a folder that was there already, empty, deletes what it wrote and leaves the folder, the user's.
	 * One that throws leaves them all.
	 */
	fun <T> during(
		context: Context,
		targets: List<File>,
		delete: () -> T,
	): T {
		update(context) { it + targets.map { file -> file.absolutePath } }
		val result = delete()
		targets.forEach { MediaIndex.delete(context.contentResolver, it) }
		update(context) { list -> targets.filter { done(it.absolutePath) }.fold(list) { left, file -> left - file.absolutePath } }
		return result
	}

	/** What deletes the IDE did not live to end left behind. Never throws. */
	fun pending(context: Context): List<File> = read(context).orEmpty().map(::File)

	fun clear(context: Context) {
		update(context) { emptyList() }
	}

	/** After a wipe: takes off the folders it deleted. One that survived stays, for the next wipe. Never throws. */
	fun dropGone(context: Context) {
		update(context) { list -> list.filterNot(::gone) }
	}

	// Surely gone: exists() is false too when it cannot tell, and a folder still there would not be wiped again.
	private fun gone(path: String) = Files.notExists(File(path).toPath(), LinkOption.NOFOLLOW_LINKS)

	private fun done(path: String) =
		gone(path) ||
			(Files.isDirectory(File(path).toPath(), LinkOption.NOFOLLOW_LINKS) && File(path).list()?.isEmpty() == true)

	/** The paths on the list; null when there is one that cannot be read. */
	private fun read(context: Context): List<String>? =
		runCatching {
			val list = file(context)
			if (!list.exists()) return@runCatching emptyList()
			list.readText().split(SEPARATOR).filter { it.isNotEmpty() }
		}.getOrNull()

	// Whole or not at all, written aside and renamed over the list: a path cut short would name another
	// folder, and the wipe would delete it. Aside in a new file each time: the wiper's and the game's
	// processes can end a wipe at once, and two writes to one file would splice their paths. A list that
	// cannot be read is left as it is: written over, it would lose the folders it names.
	@Synchronized
	private fun update(
		context: Context,
		change: (List<String>) -> List<String>,
	) {
		runCatching {
			val list = change(read(context) ?: return@runCatching)
			val target = file(context)
			// Empty, it goes, and so does what a writer killed before its rename left aside: a list of
			// nothing still tells that the feature ran.
			if (list.isEmpty()) {
				Files.deleteIfExists(target.toPath())
				target.parentFile?.listFiles { file -> file.name.startsWith(target.name + ".new") }?.forEach { it.delete() }
				return@runCatching
			}
			val written = Files.createTempFile(target.parentFile!!.toPath(), target.name + ".new.", null).toFile()
			FileOutputStream(written).use { out ->
				out.write(list.joinToString(SEPARATOR.toString()).toByteArray())
				out.fd.sync()
			}
			Files.move(written.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		}
	}
}
