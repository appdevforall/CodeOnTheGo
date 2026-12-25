package org.appdevforall.codeonthego.preferences

import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.api.ActionContextProvider
import org.appdevforall.codeonthego.app.OutsideDeletes
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.security.GradleCacheDirs
import org.appdevforall.codeonthego.security.SecureShredder
import org.appdevforall.codeonthego.utils.WipeProjectScope
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * As Instant Wipe is turned on, offers to delete the projects Recents lists outside the projects
 * folder. A wipe deletes only that folder, and while Instant Wipe is on those projects can't be
 * opened. Deleting them takes two confirmations. An offer stays pending until it is answered: a screen
 * recreated while it is up (a dark-mode or font-size change, or the app killed in the background) loses
 * the dialog, and Settings shows it again. One offer is up at a time: another Settings screen takes it
 * over, since the screen that holds it may be out of sight in another task. An offer with no screen to
 * show on is settled without asking.
 */
internal object OutsideProjectsOffer {
	@VisibleForTesting
	internal var findOutside: suspend (Context) -> List<File> = { context ->
		WipeProjectScope.outside(dao(context).dumpAll().orEmpty().map { it.location })
	}

	// The screen the offer is up on, and its dialog. A screen restored after the app was killed builds
	// each preference twice; that second build is not a new screen.
	private var shownOn = WeakReference<ComponentActivity>(null)
	private var dialog = WeakReference<Dialog>(null)

	/** Whether an editor is up. A test replaces it. */
	@VisibleForTesting
	internal var editorUp: () -> Boolean = { ActionContextProvider.getLiveActivity() != null }

	/** The open project, if it lies outside the projects folder: Instant Wipe can't be turned on under it. */
	fun openProjectOutside(): File? {
		val manager = runCatching { IProjectManager.getInstance() }.getOrNull() ?: return null
		// destroy() clears the workspace when a project closes, and keeps the path. The workspace is also
		// null for the whole of a project's first sync, with its editor up: the editor tells them apart.
		if (manager.workspace == null && !editorUp()) return null
		val open = manager.projectDirPath.takeIf { it.isNotBlank() }?.let(::File) ?: return null
		return open.takeUnless { WipeProjectScope.isInside(it, projectsRoot()) }
	}

	/**
	 * Shows the offer when there is something to delete; [then] runs once it is answered, whatever the
	 * answer, or at once when there is nothing to delete or no screen to show on. A screen whose offer
	 * another screen takes over never runs its [then].
	 */
	fun show(
		context: Context,
		then: () -> Unit,
	) {
		runCatching { SecurityPreferences.instantWipeOfferPending = true }
		present(context, then)
	}

	/** Shows again, while Instant Wipe is on, an offer the screen lost before the user answered it. */
	fun showIfPending(
		context: Context,
		then: () -> Unit,
	) {
		val pending = runCatching { SecurityPreferences.instantWipeEnabled && SecurityPreferences.instantWipeOfferPending }
		if (pending.getOrDefault(false)) present(context, then)
	}

	private fun present(
		context: Context,
		then: () -> Unit,
	) {
		val activity = activityOf(context) ?: return answered(then)
		if (shownOn.get() === activity) return
		// A dialog on a destroyed screen is already gone, and dismissing it can throw.
		runCatching { dialog.get()?.dismiss() }
		shownOn = WeakReference(activity)
		activity.lifecycleScope.launch {
			// Each with its real path, found once: the dialogs and the delete name the same folders, though a
			// link changes between them.
			val outside =
				withContext(Dispatchers.IO) {
					runCatching { findOutside(activity) }.getOrDefault(emptyList()).associateWith(::real)
				}
			// Another screen took the offer over while this one was looking.
			if (shownOn.get() !== activity) return@launch
			if (outside.isEmpty()) return@launch answered(then)
			ask(activity, outside, then)
		}
	}

	@VisibleForTesting
	internal fun settle() {
		runCatching { SecurityPreferences.instantWipeOfferPending = false }
		shownOn = WeakReference(null)
		dialog = WeakReference(null)
	}

	private fun answered(then: () -> Unit) {
		settle()
		then()
	}

	/** [outside] maps each project in Recents to its real path. */
	private fun ask(
		activity: ComponentActivity,
		outside: Map<File, File>,
		then: () -> Unit,
	) {
		val root = projectsRoot().name
		val list = outside.values.joinToString("\n") { it.path }
		dialog =
			WeakReference(
				MaterialAlertDialogBuilder(activity)
					.setTitle(activity.getString(R.string.instant_wipe_outside_title, root))
					.setMessage(activity.getString(R.string.instant_wipe_outside_message, root, list))
					.setCancelable(false)
					.setNegativeButton(R.string.instant_wipe_outside_keep) { _, _ -> answered(then) }
					.setPositiveButton(R.string.instant_wipe_outside_delete) { _, _ ->
						dialog =
							WeakReference(
								MaterialAlertDialogBuilder(activity)
									.setTitle(R.string.instant_wipe_outside_confirm_title)
									.setMessage(activity.getString(R.string.instant_wipe_outside_confirm_message, list))
									.setCancelable(false)
									.setNegativeButton(android.R.string.cancel) { _, _ -> answered(then) }
									.setPositiveButton(R.string.instant_wipe_outside_confirm) { _, _ ->
										settle()
										delete(activity, outside, then)
									}.show(),
							)
					}.show(),
			)
	}

	/** [real] maps each project in Recents to the real path the dialogs showed. */
	private fun delete(
		activity: ComponentActivity,
		real: Map<File, File>,
		then: () -> Unit,
	) {
		// Not the activity's scope: the user confirmed twice, so leaving the screen must not stop the delete.
		MainScope().launch {
			val left =
				withContext(Dispatchers.IO) {
					val outside = real.keys
					val links = outside.filter { runCatching { Files.isSymbolicLink(it.toPath()) }.getOrDefault(false) }
					OutsideDeletes.during(activity, real.values.toList() + links) {
						real.values.forEach { dir -> runCatching { SecureShredder.shredTree(dir, isCacheDir = GradleCacheDirs::isCache) } }
						links.forEach { link -> runCatching { SecureShredder.shredTree(link) } }
					}
					val (kept, gone) =
						outside.partition { real.getValue(it).exists() || Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
					runCatching { dao(activity).deleteByLocations(gone.map { it.path }) }
					kept.map { real.getValue(it) }
				}
			if (left.isEmpty()) {
				flashSuccess(activity.getString(R.string.instant_wipe_outside_deleted, projectsRoot().name))
			} else {
				flashError(activity.getString(R.string.instant_wipe_outside_failed, left.joinToString("\n") { it.path }))
			}
			then()
		}
	}

	// A project in Recents may be a link to its folder: the folder is what the offer names and deletes, and
	// the link goes with it. A delete never follows a link, so the folder is named by its real path.
	private fun real(dir: File): File = runCatching { dir.canonicalFile }.getOrDefault(dir)

	private fun dao(context: Context) = RecentProjectRoomDatabase.getDatabase(context.applicationContext, MainScope()).recentProjectDao()

	private fun activityOf(context: Context): ComponentActivity? =
		generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<ComponentActivity>().firstOrNull()
}
