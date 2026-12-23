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
 * What Instant Wipe destroys, resolved by the caller (`:app` owns the real paths like the projects
 * folder and the Room database files -- `:security` must not depend on `:app`).
 *
 * @property first small folders of secrets in plain text, the settings, emptied before anything else
 *   but the keys: the shred of the projects can take minutes, and a phone turned off meanwhile keeps
 *   what the wipe has not reached.
 * @property secureTargets the user's work, overwritten then deleted: the projects folder, the crash log
 *   beside it, the Recents DB files. See [SecureShredder] for why "secure" is best-effort only.
 * @property isSecureTargetCache which directories within [secureTargets] to delete without overwriting
 *   (Gradle's caches in the projects, [GradleCacheDirs]), so the shred stays fast.
 * @property emptied everything else the app keeps, emptied whole after the shred: all of each folder
 *   goes but [keep].
 * @property keep the marker files that keep the install the disguise ([NeutralizationMarker]).
 * @property forgetKeys removes the app's Keystore keys: what they encrypted can then never be read.
 */
data class WipePlan(
	val secureTargets: List<File>,
	val emptied: List<File>,
	val keep: Set<File>,
	val isSecureTargetCache: (File) -> Boolean = { false },
	val forgetKeys: () -> Unit = {},
	val first: List<File> = emptyList(),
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
 * Destroys what a [WipePlan] names (ADFA-6510). [Wiper] runs it in the disguise's process once every
 * other process of the app is dead, so nothing writes behind it and one pass is enough.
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
		val enumerated = (plan.first + plan.secureTargets + plan.emptied).map { it.absolutePath }
		if (dryRun) {
			log("Instant Wipe: ${enumerated.size} target(s) (DRY RUN)")
			enumerated.forEach { log("  target: $it") }
			log("DRY RUN: nothing destroyed")
			return WipeResult(dryRun = true, 0, 0, enumerated)
		}

		// An error of any kind on one step, an Error too, leaves the rest to run: the wipe never stops
		// partway. The keys first: it takes a moment, and the saved logins they encrypt are then unreadable.
		runCatching { plan.forgetKeys() }
		var deleted = 0
		plan.first.forEach { deleted += runCatching { empty(it, plan.keep) }.getOrDefault(0) }
		var shredded = 0
		// A cache check that fails overwrites the folder: slower, not less. A shred that fails still deletes.
		val isCache = { dir: File -> runCatching { plan.isSecureTargetCache(dir) }.getOrDefault(false) }
		plan.secureTargets.forEach { target ->
			runCatching { shredded += SecureShredder.shredTree(target, isCacheDir = isCache) }
				.onFailure { runCatching { SecureShredder.deleteTree(target) } }
		}
		plan.emptied.forEach { deleted += runCatching { empty(it, plan.keep) }.getOrDefault(0) }
		return WipeResult(dryRun = false, shredded, deleted, enumerated)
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
