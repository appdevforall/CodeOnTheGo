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

	// How many deletes in this process run on each folder. One that ends takes its folder off only when no
	// other still runs on it: a stopped clone's folder has two, the stop's and the clone's own as it ends.
	private val running = mutableMapOf<String, Int>()

	/** The list, beside the wipe marker: kept from backups, and deleted once it is empty. */
	internal fun file(context: Context): File = File(context.noBackupFilesDir, "outside-deletes")

	/**
	 * Runs [delete] with [targets] on the list, once each, has shared storage's index drop what it held
	 * under them ([MediaIndex]: the app's own deletes leave it there), and takes off those now gone or
	 * empty that no other delete here still runs on. A clone into a folder that was there already, empty,
	 * deletes what it wrote and leaves the folder, the user's, with its index entry. One that throws leaves
	 * them all.
	 */
	fun <T> during(
		context: Context,
		targets: List<File>,
		delete: () -> T,
	): T {
		val paths = targets.map { it.absolutePath }
		synchronized(this) { paths.forEach { running[it] = (running[it] ?: 0) + 1 } }
		var ended = false
		try {
			update(context) { list -> (list + paths).distinct() }
			val result = delete()
			ended = true
			targets.forEach { MediaIndex.delete(context.contentResolver, it, keepRoot = !gone(it.absolutePath)) }
			return result
		} finally {
			synchronized(this) {
				paths.forEach { path -> running[path]?.let { if (it > 1) running[path] = it - 1 else running.remove(path) } }
				if (ended) update(context) { list -> list.filterNot { it in paths && it !in running && done(it) } }
			}
		}
	}

	/** What deletes the IDE did not live to end left behind. Never throws. */
	fun pending(context: Context): List<File> = read(context).map(::File)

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

	/**
	 * The paths on the list. One that cannot be read counts as empty: the wipe cannot use it either, and
	 * kept, it would only name the user's folders, after a wipe too, and outlive Instant Wipe turned off.
	 */
	private fun read(context: Context): List<String> =
		runCatching {
			file(context)
				.takeIf { it.exists() }
				?.readText()
				?.split(SEPARATOR)
				?.filter { it.isNotEmpty() }
				.orEmpty()
		}.getOrDefault(emptyList())

	// Whole or not at all, written aside and renamed over the list: a path cut short would name another
	// folder, and the wipe would delete it. Aside in a new file each time: the wiper's and the game's
	// processes can end a wipe at once, and two writes to one file would splice their paths.
	@Synchronized
	private fun update(
		context: Context,
		change: (List<String>) -> List<String>,
	) {
		runCatching {
			val list = change(read(context))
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
