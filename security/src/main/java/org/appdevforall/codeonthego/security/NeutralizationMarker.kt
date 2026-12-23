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

import android.content.Context
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import java.io.File

/**
 * The Instant Wipe (ADFA-6510) tamper tripwire / neutralization marker.
 *
 * After a wipe, two empty marker files are written: `.pip` in the app's internal files dir and `.pip2`
 * in the no-backup files dir (so a cloud restore cannot strip it). On launch, either marker means the
 * install is permanently neutralized -- it shows only the "Code Breaker" disguise and never the IDE.
 *
 * [isTampered] catches the evasion of clearing app data to delete the markers: that also blanks the
 * security prefs, but the launcher **activity-alias enabled state survives a data wipe**, so blank
 * prefs + a stealth icon in place of the real one is the fingerprint of tampering. A clean fresh install
 * never matches (its default alias is enabled, not a stealth one).
 */
object NeutralizationMarker {
	private const val PIP = ".pip"
	private const val PIP2 = ".pip2"

	fun pipFile(context: Context): File = File(context.filesDir, PIP)

	fun pip2File(context: Context): File = File(context.noBackupFilesDir, PIP2)

	/**
	 * Creates both markers, the first thing a real wipe does, so that an install the wipe has not yet
	 * finished is the disguise for good however the wipe ends. Never throws.
	 */
	fun write(context: Context) {
		listOf(pipFile(context), pip2File(context)).forEach { marker ->
			runCatching {
				marker.parentFile?.mkdirs()
				marker.createNewFile()
			}
		}
	}

	/** True once Instant Wipe has neutralized this install (either marker present). */
	fun isWiped(context: Context): Boolean = runCatching { pipFile(context).exists() || pip2File(context).exists() }.getOrDefault(false)

	/**
	 * True when the markers are gone but the install still looks wiped: no marker, security prefs
	 * blank, yet a stealth launcher alias is enabled and the real icon is not. See the class doc for why
	 * this is the data-clear tamper fingerprint. False before the first unlock: the prefs can't be read
	 * then, and would read blank.
	 */
	fun isTampered(context: Context): Boolean =
		SecurityPreferences.readable &&
			isTamperSignature(
				wiped = isWiped(context),
				hideArmed = SecurityPreferences.instantHideEnabled,
				wipeArmed = SecurityPreferences.instantWipeEnabled,
				stealthAliasEnabled = LauncherAliasManager.isStealthAliasEnabled(context),
				realIconEnabled = LauncherAliasManager.isRealIconEnabled(context),
			)

	/**
	 * The pure tamper decision, split out so it is unit-testable without a PackageManager or the
	 * preference store: a post-destruct look -- a stealth alias enabled and the real icon disabled --
	 * with no marker and the security prefs blanked is the fingerprint of clearing app data to strip the
	 * markers. A clean fresh install (default alias) or a still-armed install (prefs not blank) does
	 * not match, and a present marker is handled by [isWiped] before this is reached.
	 *
	 * The real icon enabled beside a stealth one does not match either. Only a restore that failed
	 * halfway leaves that, as it enables the real icon first, and a restore runs only on an install the
	 * user brought back from the disguise, never on a wiped one: a wipe disables the real icon first.
	 * Counting it would lock that unwiped install in the disguise once the user disarmed both features.
	 */
	internal fun isTamperSignature(
		wiped: Boolean,
		hideArmed: Boolean,
		wipeArmed: Boolean,
		stealthAliasEnabled: Boolean,
		realIconEnabled: Boolean,
	): Boolean = !wiped && !hideArmed && !wipeArmed && stealthAliasEnabled && !realIconEnabled
}
