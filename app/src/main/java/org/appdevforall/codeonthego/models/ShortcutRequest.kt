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

package org.appdevforall.codeonthego.models

import android.content.Context
import android.content.Intent
import android.os.Parcelable
import androidx.core.content.IntentCompat
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.security.InstantHide

/**
 * What a launcher shortcut (a long-press on the app icon) asks for (ADFA-3010). [ShortcutActivity]
 * turns the shortcut's intent action into one of these and hands it to [MainActivity], or to the
 * live editor, which asks before leaving the open project.
 *
 * Parsing takes the action string alone, with no Android UI involved, so it can be unit tested.
 */
sealed interface ShortcutRequest : Parcelable {
	/** Show the new-project templates. */
	@Parcelize
	data object CreateProject : ShortcutRequest

	/** Show the saved projects list. */
	@Parcelize
	data object OpenProjectList : ShortcutRequest

	/** Open the project at [location], through the same path as choosing it in the app. */
	@Parcelize
	data class OpenRecent(
		val location: String,
	) : ShortcutRequest

	companion object {
		const val EXTRA_KEY = "org.appdevforall.codeonthego.SHORTCUT_REQUEST"

		const val ACTION_CREATE_PROJECT = "org.appdevforall.codeonthego.shortcut.CREATE_PROJECT"
		const val ACTION_OPEN_PROJECT = "org.appdevforall.codeonthego.shortcut.OPEN_PROJECT"
		const val ACTION_OPEN_RECENT = "org.appdevforall.codeonthego.shortcut.OPEN_RECENT"
		const val EXTRA_LOCATION = "org.appdevforall.codeonthego.shortcut.LOCATION"

		/**
		 * The request [ShortcutActivity] put on [intent], or null. Null too when Android relaunches the task
		 * from Recents: it replays the hand-off as the task's base intent, long after rule 3 checked the
		 * project, which may since have been closed or deleted; and null while Instant Hide or Instant Wipe
		 * conceals the IDE (ADFA-7375): a leftover shortcut must never open a screen or a project then.
		 */
		fun from(
			context: Context,
			intent: Intent?,
		): ShortcutRequest? {
			if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
			if (InstantHide.isConcealed(context)) return null
			return IntentCompat.getParcelableExtra(intent, EXTRA_KEY, ShortcutRequest::class.java)
		}

		/**
		 * The request for an intent action, or null for any action this app did not define, or for
		 * [ACTION_OPEN_RECENT] without a [location].
		 */
		fun parse(
			action: String?,
			location: String? = null,
		): ShortcutRequest? =
			when (action) {
				ACTION_CREATE_PROJECT -> CreateProject
				ACTION_OPEN_PROJECT -> OpenProjectList
				ACTION_OPEN_RECENT -> location?.takeIf { it.isNotBlank() }?.let { OpenRecent(it) }
				else -> null
			}
	}
}
