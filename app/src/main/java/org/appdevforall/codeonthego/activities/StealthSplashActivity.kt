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

package org.appdevforall.codeonthego.activities

import android.app.Activity
import android.os.Bundle
import org.appdevforall.codeonthego.security.InstantHide

/**
 * Launcher entry for the stealth "Code Breaker" activity-aliases (ADFA-40 / ADFA-6510).
 *
 * Separate from [LauncherActivity] purely so its splash theme can avoid the real Code On The Go
 * branding: the OS paints the system starting window from the launched activity's theme before any
 * app code runs, so routing the stealth aliases through [LauncherActivity] (whose `AppTheme.Splash`
 * shows the IDE logo) flashed that logo for ~200ms before the disguise appeared. A stealth alias is
 * enabled while the disguise is engaged (or, beside the real icon, after a restore that failed halfway),
 * so tapping it must show only the game -- this forwards straight to the cryptogram, never the IDE,
 * reusing a running one so the puzzle survives.
 */
class StealthSplashActivity : Activity() {
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		// In the disguise's process (the manifest): tapped while the app is hidden or wiped, the stealth icon
		// starts nothing of the IDE, whose process the disguise would only end again.
		if (!isFinishing) InstantHide.showDisguise(this, InstantHide.disguiseIntent(this))
	}
}
