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

import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences

/**
 * Instant Hide's two flags, read through here rather than from [SecurityPreferences] directly so a
 * test can stand in for the preferences, which need the running application.
 */
internal interface HideState {
	/** The user has armed Instant Hide. */
	val armed: Boolean

	/** The disguise is engaged. */
	var hidden: Boolean
}

internal object PreferencesHideState : HideState {
	override val armed: Boolean get() = SecurityPreferences.instantHideEnabled

	override var hidden: Boolean
		get() = SecurityPreferences.isHiddenStateActive
		set(value) {
			SecurityPreferences.isHiddenStateActive = value
		}
}
