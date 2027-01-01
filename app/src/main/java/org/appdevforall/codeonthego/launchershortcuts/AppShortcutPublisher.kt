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

package org.appdevforall.codeonthego.launchershortcuts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.os.PersistableBundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.ShortcutActivity
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Keeps the launcher's long-press menu in step with the newest recent projects (ADFA-3010), and takes
 * it away while Instant Hide or Instant Wipe conceals the IDE (ADFA-7375).
 *
 * It observes the recent-projects table instead of being called from the places that write it
 * (about ten), so a new writer cannot forget to update the menu. Every failure, from the table or
 * from the shortcut API, is logged and swallowed: a launcher problem must never stop the app.
 *
 * A recent project's shortcut id is opaque ([ShortcutIds]): a pinned id is permanent and readable
 * outside the app, so it must not carry the project's path. The path is in the shortcut's intent.
 *
 * Create project and Open project are dynamic too, not manifest shortcuts: a manifest shortcut is
 * immutable, so a pinned copy of one could not be relabelled or disabled when the IDE hides.
 *
 * Only this app's own shortcuts ([isOurs]) are changed in the normal state. Other dynamic shortcuts
 * of this app (LeakCanary publishes one in debug builds) are kept, never published again by this class,
 * and count against the launcher's limit. A conceal removes every dynamic shortcut, theirs included.
 */
class AppShortcutPublisher(
	private val context: Context,
	private val recentProjects: RecentProjectRepository,
	private val ids: ShortcutIds,
	private val scope: CoroutineScope,
	private val isConcealed: (Context) -> Boolean = InstantHide::isConcealed,
) {
	private var job: Job? = null

	// Guards [concealed] and every change to the launcher's shortcuts, so a reconcile that computed its
	// update before a conceal cannot apply it after.
	private val lock = Any()
	private var concealed = false

	/**
	 * Starts observing. Calling it again while it is running does nothing. While the IDE is concealed
	 * it conceals instead, and never opens the recent-projects database: on a wiped install that
	 * would create a new, empty one.
	 */
	fun start() {
		synchronized(lock) {
			// Decided under the lock, and only reveal() clears the flag: a hide landing between a check made
			// outside it and the start of the observer would otherwise be undone.
			if (concealed || isConcealed(context)) {
				concealed = true
				job?.cancel()
				job = null
				// Off the main thread, and only when a shortcut still shows: every cold start while hidden comes
				// here. Nothing is done if a reveal came first.
				scope.launch {
					synchronized(lock) {
						if (concealed && isConcealed(context) && anyShowing()) concealLocked(quiet = false)
					}
				}
				return
			}
			if (job?.isActive == true) return
			job =
				scope.launch {
					try {
						// No distinctUntilChanged: a project outside the newest three can have a pinned copy, so a
						// change to the list that leaves the newest three as they are still needs a reconcile.
						recentProjects.observeNewest(MAX_RECENT).collect { reconcile(it) }
					} catch (e: CancellationException) {
						throw e
					} catch (e: Exception) {
						logger.warn("Stopped following the recent projects for the launcher shortcuts", e)
					}
				}
		}
	}

	/**
	 * Takes every shortcut of this app off the launcher, for Instant Hide and Instant Wipe (ADFA-7375).
	 * Runs on the hide's own thread, before the launcher aliases are swapped. Pinned copies cannot be
	 * removed, so they are relabelled with the disguise's name and disabled. The relabel can be refused
	 * (rate-limited in the background); disabling and removing cannot, so those always happen. Never
	 * touches the recent-projects database, which a wipe is about to close. [quiet] drops the failure logs,
	 * for a real wipe: their stack traces would name the wipe.
	 */
	fun conceal(quiet: Boolean = false) {
		synchronized(lock) { concealLocked(quiet) }
	}

	private fun concealLocked(quiet: Boolean) {
		concealed = true
		job?.cancel()
		job = null
		val manager = runCatching { context.getSystemService(ShortcutManager::class.java) }.getOrNull() ?: return
		val pinned = runCatching { manager.pinnedShortcuts.filter { isOurs(it.id) } }.getOrDefault(emptyList())
		if (pinned.isNotEmpty()) {
			runCatching {
				val neutral = pinned.map { neutralShortcut(it.id) }
				if (!ShortcutManagerCompat.updateShortcuts(context, neutral) && !quiet) {
					logger.warn("The launcher did not accept the neutral labels for the pinned shortcuts")
				}
			}.onFailure { if (!quiet) logger.warn("Could not relabel the pinned shortcuts", it) }
			runCatching { manager.disableShortcuts(pinned.map { it.id }) }
				.onFailure { if (!quiet) logger.warn("Could not disable the pinned shortcuts", it) }
		}
		runCatching { manager.removeAllDynamicShortcuts() }
			.onFailure { if (!quiet) logger.warn("Could not remove the dynamic shortcuts", it) }
	}

	// A pin still enabled, or one whose relabel a rate limit refused (not marked concealed), still shows the
	// IDE; so does any dynamic shortcut. Every cold start while hidden retries until none does.
	private fun anyShowing(): Boolean =
		runCatching {
			val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
			manager.dynamicShortcuts.isNotEmpty() ||
				manager.pinnedShortcuts.any { isOurs(it.id) && (it.isEnabled || !isConcealedPin(it)) }
		}.getOrDefault(true)

	/** Ends a [conceal] when the exit gesture ends Instant Hide: the menu and the pinned copies come back. */
	fun reveal() {
		synchronized(lock) { concealed = false }
		start()
	}

	internal suspend fun reconcile(newest: List<RecentProject>) {
		try {
			publish(newest)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			logger.warn("Could not update the launcher shortcuts", e)
		}
	}

	private suspend fun publish(newest: List<RecentProject>) {
		val manager = context.getSystemService(ShortcutManager::class.java) ?: return

		val pinnedOurs = manager.pinnedShortcuts.filter { it.id.startsWith(ID_PREFIX) }
		val ours = (manager.dynamicShortcuts.filter { it.id.startsWith(ID_PREFIX) } + pinnedOurs)
		val otherDynamic = manager.dynamicShortcuts.count { !isOurs(it.id) }

		// The launcher's limit counts the manifest shortcuts, the fixed pair and every other dynamic one of
		// this app too. When it is short, the oldest recent projects are the ones left out.
		val limit = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
		val budget =
			if (limit > 0) {
				(limit - manager.manifestShortcuts.size - FIXED_IDS.size - otherDynamic).coerceIn(0, MAX_RECENT)
			} else {
				MAX_RECENT
			}
		val wanted = newest.take(budget)
		val wantedIds = wanted.map { ids.idOf(it.location) }

		// A project that fell out of the newest three but is still in the list only loses its menu
		// entry; one the user pinned to the home screen keeps working. A project that left the list
		// altogether (deleted, renamed) is disabled, so a pinned icon explains itself.
		val dropped = ours.map { it.id }.distinct().filter { it !in wantedIds }
		var relisted = emptyMap<String, String>()
		var gone = emptyList<String>()
		if (dropped.isNotEmpty()) {
			// An id cannot be turned back into a path, so every listed path is hashed instead.
			val listed = recentProjects.allLocations().associateBy(ids::idOf)
			gone = dropped.filter { it !in listed }
			relisted = dropped.filter { it in listed }.associateWith { listed.getValue(it) }
		}
		// A concealed pin of a listed project gets its own label back, as the menu shows it: the whole list is
		// read only when there is one.
		val names =
			if (relisted.keys.any { id -> pinnedOurs.any { it.id == id && isConcealedPin(it) } }) {
				recentProjects.observeNewest(Int.MAX_VALUE).first().associate { it.location to labelOf(it) }
			} else {
				emptyMap()
			}

		// A cancelled observer (a conceal cancels it) must not reach the launcher after a reveal.
		currentCoroutineContext().ensureActive()
		synchronized(lock) {
			if (concealed || isConcealed(context)) return
			apply(manager, wanted, wantedIds, relisted, gone, pinnedOurs, names)
		}
	}

	private fun apply(
		manager: ShortcutManager,
		wanted: List<RecentProject>,
		wantedIds: List<String>,
		relisted: Map<String, String>,
		gone: List<String>,
		pinnedOurs: List<ShortcutInfo>,
		names: Map<String, String>,
	) {
		// A pinned copy outside the menu keeps what a conceal gave it (the disguise's name and icon, an
		// intent naming no project) until it is restored here: its project's folder name and intent while
		// still listed, a generic label once its project left the list. A pin never concealed is left as is.
		val concealedPins = pinnedOurs.filter(::isConcealedPin).map { it.id }.toSet()
		val changed =
			relisted.filterKeys { it in concealedPins }.map { (id, location) -> restoredPin(id, location, names[location]) } +
				gone.filter { it in concealedPins }.map { unavailablePin(it) }
		if (changed.isNotEmpty() && !ShortcutManagerCompat.updateShortcuts(context, changed)) {
			logger.warn("The launcher did not accept the labels for the pinned shortcuts")
		}
		if (gone.isNotEmpty()) {
			ShortcutManagerCompat.disableShortcuts(context, gone, context.getString(string.msg_shortcut_project_missing))
		}

		// A pinned copy disabled when its project left the list, or by a conceal, works again if the project
		// returns, even when the project is not among the newest three.
		manager.enableShortcuts(FIXED_IDS + wantedIds + relisted.keys)

		// Skipped when no id, label or order would change. Id and label in rank order, not the ranks: the
		// launcher may renumber ranks when this app has other dynamic shortcuts, and the rank here is only
		// the position.
		val current =
			manager.dynamicShortcuts
				.filter { isOurs(it.id) }
				.sortedBy { it.rank }
				.map { it.id to it.shortLabel?.toString() }
		val fixed = fixedShortcuts()
		val recents = wanted.mapIndexed { i, project -> recentShortcut(project, fixed.size + i) }
		val desired = (fixed + recents).map { it.id to it.shortLabel.toString() }
		if (current == desired) return
		val shortcuts = (fixed + recents).map { it.toShortcutInfo() }
		val accepted =
			if (manager.dynamicShortcuts.none { !isOurs(it.id) }) {
				// Replaced in one call, so a launcher that rate-limits an app in the background (the call then
				// returns false) leaves the earlier menu as it was instead of a half-updated one.
				manager.setDynamicShortcuts(shortcuts)
			} else {
				// Another source's shortcuts (LeakCanary's, in debug builds) cannot go through
				// setDynamicShortcuts: only the copies the manager returns are available, and Android warns that
				// publishing those again can lose information such as icons. So ours are removed and added
				// instead, leaving the others alone. Two calls: a refused add leaves the menu without the
				// removed entries until the next update.
				val desiredIds = desired.map { it.first }
				val stale = current.map { it.first }.filter { it !in desiredIds }
				if (stale.isNotEmpty()) manager.removeDynamicShortcuts(stale)
				manager.addDynamicShortcuts(shortcuts)
			}
		if (!accepted) {
			logger.warn("The launcher did not accept the shortcuts (rate-limited); the next change to Recents or app start retries")
		}
	}

	private fun fixedShortcuts(): List<ShortcutInfoCompat> =
		listOf(
			menuShortcut(
				ID_CREATE_PROJECT,
				string.shortcut_create_project,
				R.drawable.ic_shortcut_create_project,
				ShortcutRequest.ACTION_CREATE_PROJECT,
				rank = 0,
			),
			menuShortcut(
				ID_OPEN_PROJECT,
				string.shortcut_open_project,
				R.drawable.ic_shortcut_open_project,
				ShortcutRequest.ACTION_OPEN_PROJECT,
				rank = 1,
			),
		)

	private fun menuShortcut(
		id: String,
		label: Int,
		icon: Int,
		action: String,
		rank: Int,
	): ShortcutInfoCompat {
		val text = context.getString(label)
		return builder(id)
			.setShortLabel(text)
			.setLongLabel(text)
			.setIcon(IconCompat.createWithResource(context, icon))
			.setRank(rank)
			.setIntent(Intent(context, ShortcutActivity::class.java).setAction(action))
			.build()
	}

	private fun recentShortcut(
		project: RecentProject,
		rank: Int,
	): ShortcutInfoCompat {
		val label = labelOf(project)
		return builder(ids.idOf(project.location))
			.setShortLabel(label)
			.setLongLabel(label)
			.setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_open_project))
			.setRank(rank)
			.setIntent(openRecentIntent(project.location))
			.build()
	}

	private fun openRecentIntent(location: String) =
		Intent(context, ShortcutActivity::class.java)
			.setAction(ShortcutRequest.ACTION_OPEN_RECENT)
			.putExtra(ShortcutRequest.EXTRA_LOCATION, location)

	// Published shortcuts belong to the default alias. Left unset, Android would use the package's first
	// enabled launcher activity, which while hidden is the disguise's.
	private fun builder(id: String) =
		ShortcutInfoCompat
			.Builder(context, id)
			.setActivity(ComponentName(context, LauncherAliasManager.DEFAULT_ALIAS))

	// Updates to a pinned copy outside the menu. A shortcut must have an intent. No activity: the default
	// alias may be disabled.
	private fun restoredPin(
		id: String,
		location: String,
		label: String?,
	): ShortcutInfoCompat = pinUpdate(id, label ?: File(location).name.ifBlank { location }, openRecentIntent(location))

	private fun unavailablePin(id: String): ShortcutInfoCompat =
		pinUpdate(
			id,
			context.getString(string.shortcut_project_unavailable),
			Intent(context, ShortcutActivity::class.java).setAction(Intent.ACTION_MAIN),
		)

	private fun pinUpdate(
		id: String,
		label: String,
		intent: Intent,
	): ShortcutInfoCompat =
		ShortcutInfoCompat
			.Builder(context, id)
			.setShortLabel(label)
			.setLongLabel(label)
			.setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_open_project))
			.setIntent(intent)
			.setExtras(PersistableBundle().apply { putBoolean(EXTRA_CONCEALED, false) })
			.build()

	// What a pinned copy shows while concealed: the disguise's name and icon, and an intent that carries no
	// project. No activity: the default alias may already be disabled.
	private fun neutralShortcut(id: String): ShortcutInfoCompat {
		val label = context.getString(string.stealth_app_name)
		val icon = LauncherAliasManager.stealthIcon(context).takeIf { it != 0 } ?: R.drawable.ic_shortcut_open_project
		return ShortcutInfoCompat
			.Builder(context, id)
			.setShortLabel(label)
			.setLongLabel(label)
			.setIcon(IconCompat.createWithResource(context, icon))
			.setIntent(Intent(context, ShortcutActivity::class.java).setAction(Intent.ACTION_MAIN))
			// The mark, not the label, says a pin is concealed: the label can be translated, and a project can
			// be named like the disguise.
			.setExtras(PersistableBundle().apply { putBoolean(EXTRA_CONCEALED, true) })
			.build()
	}

	private fun labelOf(project: RecentProject) = project.name.ifBlank { File(project.location).name }.ifBlank { project.location }

	companion object {
		private val logger = LoggerFactory.getLogger(AppShortcutPublisher::class.java)

		const val ID_PREFIX = ShortcutIds.ID_PREFIX
		const val MAX_RECENT = 3

		// Named to match the disguise rather than the IDE, as the recent-project ids are (ADFA-7375).
		const val ID_CREATE_PROJECT = "puzzle:new"
		const val ID_OPEN_PROJECT = "puzzle:list"
		val FIXED_IDS = listOf(ID_CREATE_PROJECT, ID_OPEN_PROJECT)

		fun isOurs(id: String) = id.startsWith(ID_PREFIX) || id in FIXED_IDS

		internal const val EXTRA_CONCEALED = "concealed"

		internal fun isConcealedPin(info: ShortcutInfo) = info.extras?.getBoolean(EXTRA_CONCEALED, false) == true
	}
}
