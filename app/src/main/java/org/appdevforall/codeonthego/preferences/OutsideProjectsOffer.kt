package org.appdevforall.codeonthego.preferences

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.security.GradleCacheDirs
import org.appdevforall.codeonthego.security.SecureShredder
import org.appdevforall.codeonthego.utils.WipeProjectScope
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import java.io.File

/**
 * As Instant Wipe is turned on, offers to delete the projects Recents lists outside the projects
 * folder. A wipe deletes only that folder, and while Instant Wipe is on those projects can't be
 * opened. Deleting them takes two confirmations.
 */
internal object OutsideProjectsOffer {
	/** The open project, if it lies outside the projects folder: Instant Wipe can't be turned on under it. */
	fun openProjectOutside(): File? {
		val manager = runCatching { IProjectManager.getInstance() }.getOrNull() ?: return null
		// destroy() clears the workspace when a project closes; the path is kept.
		if (manager.workspace == null) return null
		val open = manager.projectDirPath.takeIf { it.isNotBlank() }?.let(::File) ?: return null
		return open.takeUnless { WipeProjectScope.isInside(it, projectsRoot()) }
	}

	/** Shows the offer when there is something to delete; [then] runs once it is done with, whatever the answer. */
	fun show(
		context: Context,
		then: () -> Unit,
	) {
		val activity = activityOf(context) ?: return then()
		activity.lifecycleScope.launch {
			val outside = withContext(Dispatchers.IO) { runCatching { outsideProjects(activity) }.getOrDefault(emptyList()) }
			if (outside.isEmpty()) return@launch then()
			ask(activity, outside, then)
		}
	}

	private suspend fun outsideProjects(context: Context): List<File> =
		WipeProjectScope.outside(dao(context).dumpAll().orEmpty().map { it.location })

	private fun ask(
		activity: ComponentActivity,
		outside: List<File>,
		then: () -> Unit,
	) {
		val root = projectsRoot().name
		val list = outside.joinToString("\n") { it.path }
		MaterialAlertDialogBuilder(activity)
			.setTitle(activity.getString(R.string.instant_wipe_outside_title, root))
			.setMessage(activity.getString(R.string.instant_wipe_outside_message, root, list))
			.setCancelable(false)
			.setNegativeButton(R.string.instant_wipe_outside_keep) { _, _ -> then() }
			.setPositiveButton(R.string.instant_wipe_outside_delete) { _, _ ->
				MaterialAlertDialogBuilder(activity)
					.setTitle(R.string.instant_wipe_outside_confirm_title)
					.setMessage(activity.getString(R.string.instant_wipe_outside_confirm_message, list))
					.setCancelable(false)
					.setNegativeButton(android.R.string.cancel) { _, _ -> then() }
					.setPositiveButton(R.string.instant_wipe_outside_confirm) { _, _ -> delete(activity, outside, then) }
					.show()
			}.show()
	}

	private fun delete(
		activity: ComponentActivity,
		outside: List<File>,
		then: () -> Unit,
	) {
		// Not the activity's scope: the user confirmed twice, so leaving the screen must not stop the delete.
		MainScope().launch {
			val left =
				withContext(Dispatchers.IO) {
					outside.forEach { dir -> runCatching { SecureShredder.shredTree(dir, isCacheDir = GradleCacheDirs::isCache) } }
					val (kept, gone) = outside.partition { it.exists() }
					runCatching { dao(activity).deleteByLocations(gone.map { it.path }) }
					kept
				}
			if (left.isEmpty()) {
				flashSuccess(activity.getString(R.string.instant_wipe_outside_deleted, projectsRoot().name))
			} else {
				flashError(activity.getString(R.string.instant_wipe_outside_failed, left.joinToString("\n") { it.path }))
			}
			then()
		}
	}

	private fun dao(context: Context) = RecentProjectRoomDatabase.getDatabase(context.applicationContext, MainScope()).recentProjectDao()

	private fun activityOf(context: Context): ComponentActivity? =
		generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<ComponentActivity>().firstOrNull()
}
