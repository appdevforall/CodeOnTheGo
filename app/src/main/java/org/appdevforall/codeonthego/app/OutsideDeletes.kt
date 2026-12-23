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
	 * under them ([MediaIndex]: the app's own deletes leave it there), and takes off those now gone that no
	 * other delete here still runs on. With [contentsOnly] the folders are the user's and only what is in
	 * them goes (a clone into a folder that was there, empty): an emptied one comes off too, and keeps its
	 * index entry. One that throws leaves them all, and so does one whose [keepListed] holds as it ends: a
	 * clone's stop deletes while the clone may still write, so it leaves the folder until the clone has
	 * ended, and whichever of the two deletes ends last takes it off.
	 */
	fun <T> during(
		context: Context,
		targets: List<File>,
		contentsOnly: Boolean = false,
		keepListed: () -> Boolean = { false },
		delete: () -> T,
	): T {
		val paths = targets.map { it.absolutePath }
		synchronized(this) { paths.forEach { running[it] = (running[it] ?: 0) + 1 } }
		var ended = false
		try {
			update(context) { list -> (list + paths).distinct() }
			val result = delete()
			ended = true
			targets.forEach { target ->
				MediaIndex.delete(context.contentResolver, target, keepRoot = contentsOnly && !gone(target.absolutePath))
			}
			return result
		} finally {
			synchronized(this) {
				paths.forEach { path -> running[path]?.let { if (it > 1) running[path] = it - 1 else running.remove(path) } }
				val done = { path: String -> gone(path) || (contentsOnly && empty(path)) }
				if (ended && !keepListed()) {
					update(context) { list -> list.filterNot { it in paths && it !in running && done(it) } }
				}
			}
		}
	}

	/** What deletes the IDE did not live to end left behind. Never throws. */
	fun pending(context: Context): List<File> = read(context).orEmpty().map(::File)

	/** Turning Instant Wipe off: what is left is the user's again. Never throws. */
	@Synchronized
	fun clear(context: Context) {
		runCatching { remove(file(context)) }
	}

	/**
	 * After a wipe: takes off the folders it deleted. One that survived stays, for the next wipe. A list
	 * that cannot be read goes: the wipe could not use it, and kept, it would only name the user's folders.
	 * Never throws.
	 */
	@Synchronized
	fun dropGone(context: Context) {
		if (read(context) == null) {
			runCatching { remove(file(context)) }
		} else {
			update(context) { list -> list.filterNot(::gone) }
		}
	}

	// Surely gone: exists() is false too when it cannot tell, and a folder still there would not be wiped again.
	private fun gone(path: String) = Files.notExists(File(path).toPath(), LinkOption.NOFOLLOW_LINKS)

	private fun empty(path: String): Boolean {
		val dir = File(path)
		return Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS) && dir.list()?.isEmpty() == true
	}

	/** The paths on the list; null when there is one that cannot be read. */
	private fun read(context: Context): List<String>? =
		runCatching {
			file(context)
				.takeIf { it.exists() }
				?.readText()
				?.split(SEPARATOR)
				?.filter { it.isNotEmpty() }
				.orEmpty()
		}.getOrNull()

	// The list, and what a writer killed before its rename left aside: a list of nothing still tells that
	// the feature ran.
	private fun remove(list: File) {
		Files.deleteIfExists(list.toPath())
		list.parentFile?.listFiles { file -> file.name.startsWith(list.name + ".new") }?.forEach { it.delete() }
	}

	// Whole or not at all, written aside and renamed over the list: a path cut short would name another
	// folder, and the wipe would delete it. Aside in a new file each time: the wiper's and the game's
	// processes can end a wipe at once, and two writes to one file would splice their paths. A list that
	// cannot be read is left as it is: one read that fails once would drop the folders it names.
	@Synchronized
	private fun update(
		context: Context,
		change: (List<String>) -> List<String>,
	) {
		runCatching {
			val list = change(read(context) ?: return@runCatching)
			val target = file(context)
			if (list.isEmpty()) return@runCatching remove(target)
			val written = Files.createTempFile(target.parentFile!!.toPath(), target.name + ".new.", null).toFile()
			FileOutputStream(written).use { out ->
				out.write(list.joinToString(SEPARATOR.toString()).toByteArray())
				out.fd.sync()
			}
			Files.move(written.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		}
	}
}
