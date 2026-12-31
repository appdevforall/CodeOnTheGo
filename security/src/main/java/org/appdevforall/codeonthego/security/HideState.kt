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

/**
 * Instant Hide's flags, read through here rather than from [SecurityPreferences] directly so a
 * test can stand in for the preferences, which need the running application.
 */
internal interface HideState {
	/** The user has armed Instant Hide. */
	val armed: Boolean

	/** The user has armed Instant Wipe (ADFA-6510), which arms separately. */
	val wipeArmed: Boolean

	/** The disguise is engaged. */
	var hidden: Boolean

	/**
	 * Instant Wipe (ADFA-6510) has neutralized this install, or its markers were stripped while the
	 * stealth alias stayed (the tamper fingerprint): it is the disguise for good, whatever [hidden] says.
	 * Answered from [Neutralization], which checks once per process.
	 */
	fun neutralized(context: Context): Boolean

	/** What the last rehearsed or checked three-finger tap showed about this phone ([PhoneGestures]): a TAP value of [SecurityPreferences]. */
	var threeFingerTap: Int
		get() = SecurityPreferences.TAP_NOT_SEEN
		set(_) = Unit

	/**
	 * Reads the flags again if another process changed them since this one read them; reads in between
	 * come from memory.
	 */
	fun reread() = Unit
}

internal object PreferencesHideState : HideState {
	override val armed: Boolean get() = SecurityPreferences.instantHideEnabled

	override val wipeArmed: Boolean get() = SecurityPreferences.instantWipeEnabled

	override var hidden: Boolean
		get() = SecurityPreferences.isHiddenStateActive
		set(value) {
			SecurityPreferences.isHiddenStateActive = value
		}

	override var threeFingerTap: Int
		get() = SecurityPreferences.threeFingerTap
		set(value) {
			SecurityPreferences.threeFingerTap = value
		}

	override fun neutralized(context: Context): Boolean = Neutralization.isNeutralized(context)

	override fun reread() = SecurityPreferences.reread()
}
