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

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible

/**
 * Shows the icon and the name that this phone gives the IDE while it is hidden, so that the user finds the way back
 * (ADFA-6510). Opened once Instant Hide is on: from then on, only the user's memory has the way.
 */
class StealthIconActivity : AppCompatActivity() {
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_stealth_icon)
		findViewById<ImageView>(R.id.icon).apply {
			val icon = LauncherAliasManager.stealthIcon(context)
			isVisible = icon != 0
			setImageResource(icon)
		}
		findViewById<View>(R.id.done).setOnClickListener { finish() }
	}
}
