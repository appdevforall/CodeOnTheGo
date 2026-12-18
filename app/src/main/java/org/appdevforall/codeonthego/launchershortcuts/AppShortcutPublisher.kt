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

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.ShortcutActivity
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Keeps the launcher's long-press menu in step with the newest recent projects (ADFA-3010).
 *
 * It observes the recent-projects table instead of being called from the places that write it
 * (about ten), so a new writer cannot forget to update the menu. Every failure, from the table or
 * from the shortcut API, is logged and swallowed: a launcher problem must never stop the app.
 *
 * A recent project's shortcut id is opaque ([ShortcutIds]): a pinned id is permanent and readable
 * outside the app, so it must not carry the project's path. The path is in the shortcut's intent.
 *
 * Only shortcuts with ids starting [ID_PREFIX] are changed. Other dynamic shortcuts of this app
 * (LeakCanary publishes one in debug builds) are kept, never published again by this class, and count
 * against the launcher's limit.
 */
class AppShortcutPublisher(
	private val context: Context,
	private val recentProjects: RecentProjectRepository,
	private val ids: ShortcutIds,
	private val scope: CoroutineScope,
) {
	private var job: Job? = null

	/** Starts observing. Calling it again while it is running does nothing. */
	fun start() {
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

		val ours = (manager.dynamicShortcuts + manager.pinnedShortcuts).filter { it.id.startsWith(ID_PREFIX) }
		val otherDynamic = manager.dynamicShortcuts.count { !it.id.startsWith(ID_PREFIX) }

		// The launcher's limit counts the manifest shortcuts and every other dynamic one of this app
		// too. When it is short, the oldest recent projects are the ones left out.
		val limit = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
		val budget =
			if (limit > 0) (limit - manager.manifestShortcuts.size - otherDynamic).coerceIn(0, MAX_RECENT) else MAX_RECENT
		val wanted = newest.take(budget)
		val wantedIds = wanted.map { ids.idOf(it.location) }

		// A project that fell out of the newest three but is still in the list only loses its menu
		// entry; one the user pinned to the home screen keeps working. A project that left the list
		// altogether (deleted, renamed) is disabled, so a pinned icon explains itself.
		val dropped = ours.map { it.id }.distinct().filter { it !in wantedIds }
		var relisted = emptyList<String>()
		if (dropped.isNotEmpty()) {
			// An id cannot be turned back into a path, so every listed path is hashed instead.
			val stillListed = recentProjects.allLocations().map(ids::idOf).toSet()
			val gone = dropped.filter { it !in stillListed }
			relisted = dropped.filter { it in stillListed }
			if (gone.isNotEmpty()) {
				ShortcutManagerCompat.disableShortcuts(context, gone, context.getString(string.msg_shortcut_project_missing))
			}
		}

		// A pinned copy disabled when its project left the list works again if the project returns, even
		// when the project is not among the newest three.
		val reenable = wantedIds + relisted
		if (reenable.isNotEmpty()) manager.enableShortcuts(reenable)

		// Skipped when no id, label or order would change. Id and label in rank order, not the ranks: the
		// launcher may renumber ranks when this app has other dynamic shortcuts, and the rank here is only
		// the position.
		val current =
			manager.dynamicShortcuts
				.filter { it.id.startsWith(ID_PREFIX) }
				.sortedBy { it.rank }
				.map { it.id to it.shortLabel?.toString() }
		val desired = wanted.map { ids.idOf(it.location) to labelOf(it) }
		if (current == desired) return
		val shortcuts = wanted.mapIndexed { rank, project -> shortcutFor(project, rank).toShortcutInfo() }
		val accepted =
			if (otherDynamic == 0) {
				// Replaced in one call, so a launcher that rate-limits an app in the background (the call then
				// returns false) leaves the earlier menu as it was instead of a half-updated one.
				manager.setDynamicShortcuts(shortcuts)
			} else {
				// Another source's shortcuts (LeakCanary's, in debug builds) cannot go through
				// setDynamicShortcuts: only the copies the manager returns are available, and Android warns that
				// publishing those again can lose information such as icons. So ours are removed and added
				// instead, leaving the others alone. Two calls: a refused add leaves the menu without the
				// removed entries until the next update.
				val stale = current.map { it.first }.filter { it !in wantedIds }
				if (stale.isNotEmpty()) manager.removeDynamicShortcuts(stale)
				manager.addDynamicShortcuts(shortcuts)
			}
		if (!accepted) {
			logger.warn("The launcher did not accept the shortcuts (rate-limited); the next change to Recents or app start retries")
		}
	}

	private fun shortcutFor(
		project: RecentProject,
		rank: Int,
	): ShortcutInfoCompat {
		val label = labelOf(project)
		return ShortcutInfoCompat
			.Builder(context, ids.idOf(project.location))
			.setShortLabel(label)
			.setLongLabel(label)
			.setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_open_project))
			.setRank(rank)
			.setIntent(
				Intent(context, ShortcutActivity::class.java)
					.setAction(ShortcutRequest.ACTION_OPEN_RECENT)
					.putExtra(ShortcutRequest.EXTRA_LOCATION, project.location),
			).build()
	}

	private fun labelOf(project: RecentProject) = project.name.ifBlank { File(project.location).name }.ifBlank { project.location }

	companion object {
		private val logger = LoggerFactory.getLogger(AppShortcutPublisher::class.java)

		const val ID_PREFIX = ShortcutIds.ID_PREFIX
		const val MAX_RECENT = 3
	}
}
