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

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.activities.editor.EditorActivityKt
import org.appdevforall.codeonthego.api.ActionContextProvider
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.launchershortcuts.isOpenableFromShortcut
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.security.InstantHide
import org.koin.android.ext.android.inject
import java.util.UUID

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

		val request =
			ShortcutRequest.parse(intent?.action, intent?.getStringExtra(ShortcutRequest.EXTRA_LOCATION))
		// Counted before the setup check, which runs off the main thread, so taps keep their order.
		val tap = if (request != null) ++newestTap else newestTap

		lifecycleScope.launch {
			val setupComplete = isIdeSetupComplete()
			// A hide can land while the check runs: then neither a hand-off nor a toast may happen. A
			// newer tap can come in too, and the newest request wins (rule 6).
			if (tap != newestTap || InstantHide.isConcealed(this@ShortcutActivity)) {
				finish()
				return@launch
			}
			follow(request, tap, setupComplete)
		}
	}

	private fun follow(
		request: ShortcutRequest?,
		tap: Long,
		setupComplete: Boolean,
	) {
		// Rule 1: like DeepLinkActivity, never act before the IDE is usable. MainActivity sits past
		// LauncherActivity and OnboardingActivity, which enforce the terms, permissions, JDK and SDK
		// install and the storage check, so LauncherActivity decides what the user needs first.
		if (!setupComplete) {
			val message = getString(string.msg_shortcut_setup_incomplete, getString(string.app_name))
			Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
			startActivity(
				Intent(this, LauncherActivity::class.java).apply {
					addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
				},
			)
			finish()
			return
		}

		// Rule 2: an action this app did not define is ignored.
		if (request == null) {
			finish()
			return
		}

		// Rule 3: a recent project is opened only if it is still in the user's recent list and its folder
		// still exists. Any failure reading either counts as "not there".
		if (request is ShortcutRequest.OpenRecent) {
			lifecycleScope.launch {
				val openable = recentProjects.isOpenableFromShortcut(request.location)
				// The newest request wins (rule 6). Every tap gets its own instance, and this check runs off the
				// main thread, so a newer tap can be handed off while it runs. Handing this one off now would open
				// the older project over it, and its "missing" message would be about a request already replaced.
				// A hide can land while the lookup runs too: then neither the hand-off nor the toast may happen.
				if (tap != newestTap || InstantHide.isConcealed(this@ShortcutActivity)) {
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
		// onNewIntent, and closes none of them, so their state is kept (see [shortcutHandOffFlags]).
		// Android 9 and 10 ignore REORDER_TO_FRONT when MainActivity is the task's root (a cold start from
		// a shortcut) and the Intent filterEquals the root's: they only bring the task forward. A fresh
		// data Uri per tap ([shortcutHandOffData]) makes them push a new MainActivity instead. Any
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
				if (!toEditor) data = shortcutHandOffData()
			},
		)
	}

	private companion object {
		// Counts the requests this app defines (rule 2), so the setup check and a recent project's check can
		// tell whether a newer tap came in while they ran. Read and written on the main thread only: onCreate,
		// and the checks' continuations, which lifecycleScope resumes there.
		var newestTap = 0L
	}
}

/**
 * The flags for the hand-off Intent: NEW_TASK and SINGLE_TOP, as DeepLinkActivity uses.
 *
 * REORDER_TO_FRONT is added only for MainActivity, which is the target only when no editor instance
 * exists that is not finishing. It brings an existing MainActivity to the front of its task, where
 * [MainActivity.onNewIntent] gets the request, without finishing what was above it: CLEAR_TOP did
 * that and lost the state of a terminal or a plugin screen. It is left out for the editor, which is
 * singleTask and reuses its instance through onNewIntent anyway. On Android 9 and 10 the flag alone
 * is not enough when MainActivity roots the task; see [shortcutHandOffData].
 */
internal fun shortcutHandOffFlags(toEditor: Boolean): Int {
	val base = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
	return if (toEditor) base else base or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
}

/**
 * A data Uri unique to each MainActivity hand-off. Android 9 and 10 honour REORDER_TO_FRONT only for a
 * caller in the same task, and ShortcutActivity is not. When MainActivity is the task's root and the
 * new Intent filterEquals the root's (extras do not count), they only bring the task forward and the
 * request is lost under Preferences or the terminal. A different Uri makes them push a new MainActivity,
 * which handles the request in onCreate. Random, not a counter: the root can outlive the process.
 * Android 11+ reorders by component before comparing Intents, so there it changes nothing.
 * Nothing reads it: MainActivity takes the request from the extra only.
 */
internal fun shortcutHandOffData(): Uri = Uri.fromParts(SHORTCUT_HAND_OFF_SCHEME, UUID.randomUUID().toString(), null)

private const val SHORTCUT_HAND_OFF_SCHEME = "codeonthego-shortcut"
