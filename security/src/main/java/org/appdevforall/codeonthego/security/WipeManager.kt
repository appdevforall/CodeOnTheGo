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

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * What Instant Wipe destroys, resolved by the caller (`:app` owns the real paths like the projects
 * folder and the Room database files -- `:security` must not depend on `:app`).
 *
 * @property first small folders of secrets in plain text, the settings, emptied before anything else
 *   but the keys: the delete of the projects can take minutes, and a phone turned off meanwhile keeps
 *   what the wipe has not reached.
 * @property secureTargets the user's work: the projects folder, the crash log beside it, the Recents DB
 *   files. Each is deleted on a thread of its own, the user's own files before Gradle's caches.
 * @property isSecureTargetCache which directories within [secureTargets] to delete last (Gradle's caches
 *   in the projects, [GradleCacheDirs]): they are the biggest trees and the least the user's.
 * @property bulkDelete deletes, in a few calls, what shared storage's index (MediaStore) holds under a
 *   secure target, files and their index entries: before the file-by-file delete, which takes what the
 *   index missed, all but Gradle's caches; with them once the rest is gone and before the caches go file
 *   by file; and with them again after, for the index entries of what the file-by-file delete took.
 *   See [MediaIndex].
 * @property emptied everything else the app keeps, emptied whole, on a thread of its own: all of each
 *   folder goes but [keep].
 * @property keep the marker files that keep the install the disguise ([NeutralizationMarker]).
 * @property last files kept while every other step runs, for [finish]: the list of folders outside the
 *   projects folder that the wipe is deleting, which a wipe cut short must find again to finish them.
 * @property finish runs once every other step has ended: takes off that list the folders now gone, and
 *   deletes it once none is left. One that survived stays listed for the next wipe.
 * @property forgetKeys removes the app's Keystore keys: what they encrypted can then never be read.
 */
data class WipePlan(
	val secureTargets: List<File>,
	val emptied: List<File>,
	val keep: Set<File>,
	val isSecureTargetCache: (File) -> Boolean = { false },
	val forgetKeys: () -> Unit = {},
	val first: List<File> = emptyList(),
	val bulkDelete: (target: File, caches: Boolean) -> Unit = { _, _ -> },
	val last: List<File> = emptyList(),
	val finish: () -> Unit = {},
)

/**
 * Outcome of a [WipeManager.wipe] call; [enumeratedTargets] is populated in dry-run too. [deleted]
 * counts the entries of the emptied folders that are gone.
 */
data class WipeResult(
	val dryRun: Boolean,
	val secureShredded: Int,
	val deleted: Int,
	val enumeratedTargets: List<String>,
)

/**
 * Destroys what a [WipePlan] names (ADFA-6510). [Wiper] runs it in the wiper's process, or in the
 * disguise's when the wiper cannot be reached, once every other process of the app is dead, so nothing
 * writes behind it and one pass is enough.
 *
 * In **dry-run** mode (the `/sdcard/Download/CodeOnTheGo.nowipe` QA override, see
 * [SecurityOverride.isWipeDryRun]) it enumerates every target for the log and destroys nothing.
 */
object WipeManager {
	/**
	 * @param log sink for a dry run's progress (logcat, for QA). A real wipe logs nothing: a line in
	 *   logcat would tell whoever holds the device that a wipe ran, and how much it destroyed.
	 */
	fun wipe(
		plan: WipePlan,
		dryRun: Boolean,
		log: (String) -> Unit = {},
	): WipeResult {
		val enumerated = (plan.first + plan.secureTargets + plan.emptied + plan.last).map { it.absolutePath }
		if (dryRun) {
			log("Instant Wipe: ${enumerated.size} target(s) (DRY RUN)")
			enumerated.forEach { log("  target: $it") }
			log("DRY RUN: nothing destroyed")
			return WipeResult(dryRun = true, 0, 0, enumerated)
		}

		// An error of any kind on one step, an Error too, leaves the rest to run: the wipe never stops
		// partway. The keys first: it takes a moment, and the saved logins they encrypt are then unreadable.
		runCatching { plan.forgetKeys() }
		val deleted = AtomicInteger()
		val keep = plan.keep + plan.last
		plan.first.forEach { deleted.addAndGet(runCatching { empty(it, keep) }.getOrDefault(0)) }
		val shredded = AtomicInteger()
		// A cache check that fails puts the folder among the user's files: it goes, only sooner.
		val isCache = { dir: File -> runCatching { plan.isSecureTargetCache(dir) }.getOrDefault(false) }
		val secure: List<() -> Unit> =
			plan.secureTargets.map { target ->
				{
					// Not the caches yet: the user's files the index does not hold, such as .git, go before them.
					// The index takes the caches once those are gone, before the rest of the caches goes file by file.
					runCatching { plan.bulkDelete(target, false) }
					runCatching {
						shredded.addAndGet(SecureShredder.shredTree(target, isCache) { plan.bulkDelete(target, true) })
					}
					// Whatever is left: the file-by-file delete leaves a file it could not delete, and a folder a
					// file was written into after it was listed, without throwing.
					runCatching { SecureShredder.deleteTree(target) }
					// The index entries of what the file-by-file delete took.
					runCatching { plan.bulkDelete(target, true) }
				}
			}
		val private = { plan.emptied.forEach { deleted.addAndGet(runCatching { empty(it, keep) }.getOrDefault(0)) } }
		// Shared storage goes a file at a time through Android's storage layer (FUSE), the app's own
		// folders a hundred times faster: neither waits for the other.
		runAll(secure + private)
		runCatching { plan.finish() }
		return WipeResult(dryRun = false, shredded.get(), deleted.get(), enumerated)
	}

	/** Runs each job on a thread of its own and waits for them all; a job whose thread cannot start runs here. */
	private fun runAll(jobs: List<() -> Unit>) {
		val threads =
			jobs.mapNotNull { job ->
				runCatching { Thread({ runCatching(job) }, "Wipe").apply { start() } }
					.getOrElse {
						runCatching(job)
						null
					}
			}
		// An interrupt does not cut the wait short: the wipe ends only when every job has.
		threads.forEach { thread -> while (thread.isAlive) runCatching { thread.join() } }
	}

	/**
	 * Deletes everything in [dir] but the files in [keep], and the folders that hold them. A link is
	 * removed, never followed. Returns how many entries went.
	 */
	internal fun empty(
		dir: File,
		keep: Set<File>,
	): Int {
		var deleted = 0
		// A folder its owner cannot read lists as empty, which would keep all that is in it.
		if (SecureShredder.isRealDir(dir)) SecureShredder.openUp(dir)
		dir.listFiles().orEmpty().forEach { child ->
			runCatching {
				when {
					child in keep -> Unit
					keep.any { it.startsWith(child) } && SecureShredder.isRealDir(child) -> deleted += empty(child, keep)
					SecureShredder.deleteTree(child) -> deleted++
				}
			}
		}
		return deleted
	}
}
