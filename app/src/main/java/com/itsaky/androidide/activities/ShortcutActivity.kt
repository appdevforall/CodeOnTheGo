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

package com.itsaky.androidide.activities

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.itsaky.androidide.activities.editor.EditorActivityKt
import com.itsaky.androidide.api.ActionContextProvider
import com.itsaky.androidide.deeplink.PendingDeepLinkOpen
import com.itsaky.androidide.launchershortcuts.isOpenableFromShortcut
import com.itsaky.androidide.models.ShortcutRequest
import com.itsaky.androidide.repositories.RecentProjectRepository
import com.itsaky.androidide.resources.R.string
import com.itsaky.androidide.security.InstantHide
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * The target of the launcher shortcuts (ADFA-3010). Never shows UI: it turns the shortcut's intent
 * into a [ShortcutRequest], checks it, and hands it to [MainActivity], or to the editor when one is
 * open. Modelled on [DeepLinkActivity].
 *
 * Not exported. Android starts a shortcut on the app's behalf, so nothing else needs to reach it, and
 * `ShortcutTargetsNotExportedTest` keeps it that way.
 */
class ShortcutActivity : ComponentActivity() {
	private val recentProjects: RecentProjectRepository by inject()
	private val pendingDeepLinkOpen: PendingDeepLinkOpen by inject()

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		// Rule 0 (ADFA-7375): while Instant Hide or Instant Wipe conceals the IDE, a leftover pinned shortcut
		// shows the disguise and nothing else, as LauncherActivity and DeepLinkActivity do.
		if (InstantHide.redirectIfHidden(this)) return

		// Rule 1: like DeepLinkActivity, never act before the IDE is usable. MainActivity sits past
		// LauncherActivity and OnboardingActivity, which enforce the terms, permissions, JDK and SDK
		// install and the storage check, so LauncherActivity decides what the user needs first.
		if (!isIdeSetupComplete()) {
			Toast.makeText(applicationContext, getString(string.msg_shortcut_setup_incomplete), Toast.LENGTH_LONG).show()
			startActivity(
				Intent(this, LauncherActivity::class.java).apply {
					addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
				},
			)
			finish()
			return
		}

		// Rule 2: an action this app did not define is ignored.
		val request =
			ShortcutRequest.parse(intent?.action, intent?.getStringExtra(ShortcutRequest.EXTRA_LOCATION))
		if (request == null) {
			finish()
			return
		}

		// Rule 3: a recent project is opened only if it is still in the user's recent list and its folder
		// still exists. Any failure reading either counts as "not there".
		if (request is ShortcutRequest.OpenRecent) {
			lifecycleScope.launch {
				val openable = recentProjects.isOpenableFromShortcut(request.location)
				// A hide can land while the lookup runs: then neither the hand-off nor the toast may happen.
				if (InstantHide.isConcealed(this@ShortcutActivity)) {
					finish()
					return@launch
				}
				if (openable) {
					handOff(request)
				} else {
					Toast.makeText(applicationContext, getString(string.msg_shortcut_project_missing), Toast.LENGTH_LONG).show()
				}
				finish()
			}
			return
		}

		handOff(request)
		finish()
	}

	private fun handOff(request: ShortcutRequest) {
		// Rule 4: with a project open in the editor, every request goes to the editor. It asks the
		// user before leaving the project (it knows about unsaved files) and carries the request out
		// itself, because starting MainActivity would do nothing: MainActivity is the root of that
		// task, so Android only brings the task forward. ActionContextProvider tracks the live editor
		// instance, as DeepLinkActivity relies on.
		//
		// Rule 5: with no editor the target is MainActivity, and it may not be on top: Preferences, the
		// Add-ons manager, the terminal or a plugin screen can sit above it, and MainActivity is standard
		// launch mode, so Android would only bring the task forward and the request would never arrive.
		// REORDER_TO_FRONT moves the existing MainActivity above them and delivers the request to its
		// onNewIntent, and closes none of them, so their state is kept (see [shortcutHandOffFlags]). Any
		// editor instance that is not finishing, live or not (getLiveActivity() can miss a live one), gets
		// the request instead (singleTask, so it reuses that instance). A shortcut fired after a project is
		// tapped but before the editor's onCreate goes to MainActivity; no editor exists yet, so nothing is
		// lost.
		val toEditor = ActionContextProvider.getLiveActivity() != null || ActionContextProvider.hasEditorInstance()
		val target = if (toEditor) EditorActivityKt::class.java else MainActivity::class.java
		// Rule 6: the newest request wins. An editor that is finishing may hold a project switch the user
		// confirmed earlier, which it opens once it is destroyed, over the screen this shortcut shows. A
		// finishing editor never gets the shortcut (both checks above skip it), so the request is dropped
		// here. A request armed by an editor that is not finishing is left to that editor, which gets the
		// shortcut.
		if (!toEditor) pendingDeepLinkOpen.supersede()

		startActivity(
			Intent(this, target).apply {
				putExtra(ShortcutRequest.EXTRA_KEY, request)
				addFlags(shortcutHandOffFlags(toEditor))
			},
		)
	}
}

/**
 * The flags for the hand-off Intent: NEW_TASK and SINGLE_TOP, as DeepLinkActivity uses.
 *
 * REORDER_TO_FRONT is added only for MainActivity, which is the target only when no editor instance
 * exists that is not finishing. It brings an existing MainActivity to the front of its task, where
 * [MainActivity.onNewIntent] gets the request, without finishing what was above it: CLEAR_TOP did
 * that and lost the state of a terminal or a plugin screen. It is left out for the editor, which is
 * singleTask and reuses its instance through onNewIntent anyway.
 */
internal fun shortcutHandOffFlags(toEditor: Boolean): Int {
	val base = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
	return if (toEditor) base else base or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
}
