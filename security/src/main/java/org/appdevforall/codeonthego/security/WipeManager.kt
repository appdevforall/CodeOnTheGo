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

/**
 * What Instant Wipe destroys, resolved by the caller (`:app` owns the real paths like
 * `Environment.PROJECTS_DIR` and the Room database files -- `:security` must not depend on `:app`).
 *
 * @property secureTargets sensitive files/trees to overwrite-then-delete (project source, the Recents
 *   DB files). See [SecureShredder] for why "secure" is best-effort only.
 * @property fastDeleteTargets trees to plain-delete fast: regenerable ones (Gradle/build/`cacheDir`),
 *   and ones too large to overwrite in an instant, such as the terminal's home folder with its SDK,
 *   which also holds secrets (SSH keys, shell history).
 * @property isSecureTargetCache which directories within [secureTargets] to fast plain-delete instead
 *   of shredding (regenerable caches, such as [GradleCacheDirs] -- keeps the shred fast).
 * @property markerFiles tripwire files a real wipe creates before anything else (e.g. `.pip` / `.pip2`).
 */
data class WipePlan(
	val secureTargets: List<File>,
	val fastDeleteTargets: List<File>,
	val markerFiles: List<File>,
	val isSecureTargetCache: (File) -> Boolean = { false },
)

/**
 * The Android-side work Instant Wipe needs but `:security` cannot reach across the module boundary;
 * `:app` implements it. All of it is kept behind this interface so [WipeManager] stays a pure,
 * unit-testable orchestrator over [File]s.
 */
interface WipeTeardown {
	/**
	 * Release every runtime hold on the targets BEFORE anything is deleted: cancel and stop the
	 * Gradle build service, stop the Termux session, kill the app's other processes
	 * ([AppProcessKiller]), close the project (`IProjectManager.destroy()`) and the editor tab cache,
	 * and close the Recents Room database (so no live connection resurrects its file). Called in both
	 * real and dry-run modes. A real wipe also removes the saved logins here, before the shred.
	 */
	fun stopEverything()

	/** Reset open-project bookkeeping so nothing reopens a deleted dir (`lastOpenedProject`, etc.). */
	fun resetBookkeeping()

	/** Blank the security/app preferences, leaving the post-destruct state. */
	fun clearPreferences()
}

/**
 * Outcome of a [WipeManager.wipe] call; [enumeratedTargets] is populated in dry-run too.
 * [secureShredded] counts the files shredded over both passes, [fastDeleted] the fast-delete targets
 * gone after the second pass.
 */
data class WipeResult(
	val dryRun: Boolean,
	val secureShredded: Int,
	val fastDeleted: Int,
	val markersWritten: Int,
	val enumeratedTargets: List<String>,
)

/**
 * Orchestrates Instant Wipe (ADFA-6510): drop the tripwire markers, stop the world, destroy the user's
 * work, reset state. Presenting the disguise ([CryptogramActivity]) is the caller's job.
 *
 * In **dry-run** mode (the `/sdcard/Download/CodeOnTheGo.nowipe` QA override, see
 * [SecurityOverride.isWipeDryRun]) it runs the real teardown, which stops the build, the shells and the
 * tooling server, and enumerates every target for the log, but destroys nothing and leaves
 * prefs/markers untouched -- so the irreversible feature can be exercised on a real device without
 * data loss.
 */
object WipeManager {
	/**
	 * @param log sink for a dry run's progress (logcat, for QA). A real wipe logs nothing: a line in
	 *   logcat would tell whoever holds the device that a wipe ran, and how much it destroyed.
	 */
	fun wipe(
		plan: WipePlan,
		teardown: WipeTeardown,
		dryRun: Boolean,
		log: (String) -> Unit = {},
	): WipeResult = wipe(plan, teardown, dryRun, log, betweenPasses = {})

	/** [betweenPasses] lets a test write a file back between the two delete passes. */
	internal fun wipe(
		plan: WipePlan,
		teardown: WipeTeardown,
		dryRun: Boolean,
		log: (String) -> Unit,
		betweenPasses: () -> Unit,
	): WipeResult {
		val enumerated = (plan.secureTargets + plan.fastDeleteTargets).map { it.absolutePath }
		if (dryRun) {
			log("Instant Wipe: ${enumerated.size} target(s) (DRY RUN)")
			enumerated.forEach { log("  target: $it") }
		}

		// Drop the durable wipe markers FIRST, before the teardown, any destruction or pref-clearing. If the
		// process dies mid-wipe (user swipes the app away, OS kill), the next launch must still read isWiped
		// and stay the disguise -- independent of the now-blank prefs and of whether the alias swap succeeded
		// (ADFA-6510 review F02). The teardown can wait 2 s for the other processes to exit: a death in that
		// wait, with no marker yet, would leave a hidden install with its work in place, which the exit
		// gesture restores. Safe to write before the shred: the markers live in filesDir /
		// noBackupFilesDir, outside every secure-shred and fast-delete target.
		var markers = 0
		if (!dryRun) {
			plan.markerFiles.forEach { marker ->
				runCatching {
					marker.parentFile?.mkdirs()
					marker.createNewFile()
					if (marker.exists()) markers++
				}
			}
		}

		// Release handles before the deletes, in both modes -- a delete while the build/editor holds files
		// fails piecemeal, and running teardown in dry-run is how QA verifies it. A dry run deletes nothing,
		// but it does stop the build, the shells and the tooling server.
		teardown.stopEverything()

		if (dryRun) {
			log("DRY RUN: nothing destroyed; preferences and markers left untouched")
			return WipeResult(dryRun = true, 0, 0, 0, enumerated)
		}

		// Two passes. A write already under way when teardown killed the other processes, or one from a
		// thread of this process, can put a file back behind the first pass. The second costs little:
		// what the first removed is gone. fastDeleted counts the targets gone after the second pass.
		var shredded = 0
		var deleted = 0
		// An error of any kind on one target, an Error too, leaves the rest to run: the wipe never stops
		// partway.
		for (pass in 1..2) {
			if (pass == 2) betweenPasses()
			plan.secureTargets.forEach {
				runCatching { shredded += SecureShredder.shredTree(it, isCacheDir = plan.isSecureTargetCache) }
			}
			plan.fastDeleteTargets.forEach { target ->
				if (runCatching { SecureShredder.deleteTree(target) }.getOrDefault(false) && pass == 2) deleted++
			}
		}

		teardown.resetBookkeeping()
		teardown.clearPreferences()

		return WipeResult(dryRun = false, shredded, deleted, markers, enumerated)
	}
}
