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

/**
 * The entry point to Instant Wipe (ADFA-6510). Implemented in `:app`, which knows the projects folder
 * and the Room database a wipe destroys. `:security` resolves it through [WipeServiceProvider] on the
 * `Application`, so `:security` keeps no dependency on `:app`.
 */
interface WipeService {
	/**
	 * Engages Instant Wipe from [context], an activity or, with none on screen, the Application: marks the
	 * install wiped and starts the disguise, whose own process ends the IDE and destroys the user's work behind it ([Wiper]) -- or, when the dry-run
	 * override is present ([SecurityOverride.isWipeDryRun]), enumerates and logs the targets without
	 * deleting anything.
	 */
	fun trigger(context: Context)

	/** What the wipe destroys, with the real paths. Never throws: a path it cannot resolve is left out. */
	fun plan(): WipePlan
}

/**
 * Implemented by the `Application` so any security surface (IDE screens, the disguise, the terminal)
 * can reach the `:app`-owned [WipeService] via
 * `(context.applicationContext as? WipeServiceProvider)?.wipeService`.
 */
interface WipeServiceProvider {
	val wipeService: WipeService
}
