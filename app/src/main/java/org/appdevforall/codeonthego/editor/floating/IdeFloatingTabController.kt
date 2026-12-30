
package org.appdevforall.codeonthego.editor.floating

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.activities.editor.FileSaveOutcome
import org.appdevforall.codeonthego.floating.model.DockingEvent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.permission.OverlayPermission
import org.appdevforall.codeonthego.floating.service.FloatingTabService
import org.appdevforall.codeonthego.floating.window.InitialBounds
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.ui.MetricsCarouselController
import org.appdevforall.codeonthego.utils.recordProjectModified
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

private val log = LoggerFactory.getLogger(IdeFloatingTabController::class.java)

/**
 * Bridges the editor activity to the floating-window system: turns an editor file tab into a
 * floating window and back.
 *
 * - Undock: persist the docked panel, close its docked tab, then float a fresh panel built against
 *   the service's window context (so it survives this activity being destroyed).
 * - Redock/Close ([DockingManager.events]): persist and release the floating panel, and for redock,
 *   re-open the file as a docked tab.
 */
class IdeFloatingTabController(
	private val activity: EditorHandlerActivity,
) {
	private var undockCounter = 0

	fun start() {
		activity.lifecycleScope.launch {
			DockingManager.events.collect(::onEvent)
		}
	}

	fun undock(fileIndex: Int) {
		if (!OverlayPermission.canDrawOverlays(activity)) {
			activity.startActivity(OverlayPermission.requestIntent(activity))
			return
		}

		val panel = activity.getEditorAtIndex(fileIndex) ?: return
		val file = panel.file ?: return
		// The floating panel reads the file again, and it may have grown since this tab loaded it.
		// Checked before the save, so a refusal leaves both the tab and the file on disk alone.
		if (activity.refuseIfTooLarge(file)) return

		val recentProjects = activity.recentProjectRepository
		activity.lifecycleScope.launch {
			// Repeated because the user can type between the write and this coroutine resuming, and
			// closing the tab would lose that text. Limited because a plugin can edit the text after
			// every save.
			var attempts = 0
			do {
				if (attempts++ == MAX_UNDOCK_SAVES) {
					Toast.makeText(activity, activity.getString(R.string.msg_undock_save_failed, file.name), Toast.LENGTH_LONG).show()
					return@launch
				}
				val outcome = AtomicReference(FileSaveOutcome.FAILED)
				val saved = activity.saveFileResult(file, outcome)
				// Instant Hide or Instant Wipe may have started while the file was saving. Its clean-up closed
				// only the floating windows that existed then, so floating this one now would put the editor
				// above the disguise. The file stays docked, in an activity the hide or wipe is finishing.
				if (InstantHide.isHidden(activity)) return@launch
				if (!saved) {
					// Nothing to say if the user closed the tab meanwhile.
					if (outcome.get() != FileSaveOutcome.NOT_OPEN) {
						Toast.makeText(activity, activity.getString(R.string.msg_undock_save_failed, file.name), Toast.LENGTH_LONG).show()
					}
					return@launch
				}
			} while (panel.isModified)
			// Again, now that unsaved text is on disk: it can be larger than the file it replaced.
			if (activity.refuseIfTooLarge(file)) return@launch
			panel.markAsSaved()
			// Not fileIndex: another tab, or this one, may have closed during the save.
			val index = activity.findIndexOfEditor(panel)
			if (index < 0) return@launch
			activity.closeFile(index) {}
			DockingManager.undock(
				EditorPanelDockableContent(file) { recordProjectModified(recentProjects) },
				InitialBounds.cascaded(activity, undockCounter++),
			)
			FloatingTabService.ensureRunning(activity.applicationContext)
		}
	}

	/**
	 * Float the metrics carousel, moving it out of the editor. [MetricsCarouselDockableContent]
	 * rebinds the same controller, since only one carousel may be live at a time.
	 */
	fun floatMetricsCarousel(
		controller: MetricsCarouselController,
		title: String,
		onUndocked: () -> Unit,
	) {
		if (!OverlayPermission.canDrawOverlays(activity)) {
			activity.startActivity(OverlayPermission.requestIntent(activity))
			return
		}
		if (DockingManager.isFloating(MetricsCarouselDockableContent.ID)) {
			return
		}

		onUndocked()
		DockingManager.undock(
			MetricsCarouselDockableContent(controller, title),
			InitialBounds.cascaded(activity, undockCounter++),
		)
		FloatingTabService.ensureRunning(activity.applicationContext)
	}

	/** Bring the floating metrics carousel back into the editor. */
	fun redockMetricsCarousel() {
		DockingManager.dock(MetricsCarouselDockableContent.ID)
	}

	fun floatPluginTab(
		tabId: String,
		title: String,
		remove: () -> Unit,
	) {
		if (!OverlayPermission.canDrawOverlays(activity)) {
			activity.startActivity(OverlayPermission.requestIntent(activity))
			return
		}
		remove()
		DockingManager.undock(
			PluginTabDockableContent(tabId, title),
			InitialBounds.cascaded(activity, undockCounter++),
		)
		FloatingTabService.ensureRunning(activity.applicationContext)
	}

	/** True when a floating file window holds edits that are not written to disk yet. */
	fun hasUnsavedChanges(): Boolean = DockingManager.windows.value.any { (it.content as? EditorPanelDockableContent)?.isModified == true }

	/**
	 * Saves every modified floating file panel and leaves its window open.
	 *
	 * "Save and close" calls this before it commits the close, so a panel that fails to save aborts
	 * the close and keeps its edits. [closeAll] runs too late for that: by then the project is
	 * already closing, so all it can do with a failed save is discard the changes.
	 *
	 * @return `false` if any modified panel failed to save. Every panel is still attempted.
	 */
	suspend fun saveAll(): Boolean {
		var allSaved = true
		for (tab in DockingManager.windows.value) {
			val panel = tab.content as? EditorPanelDockableContent ?: continue
			if (panel.isModified && !savePanel(panel)) {
				allSaved = false
			}
		}
		return allSaved
	}

	/**
	 * Tears down every floating window because the project is closing: a docked plugin tab or file
	 * panel is closed with the project, and an undocked one is the same tab in another window.
	 *
	 * File panels are saved (when [save] is set, i.e. the user chose "save and close") and released
	 * inline, not through [onEvent]: that coroutine dies with the finishing activity, and it saves
	 * unconditionally, which would defeat "close without saving". Hence [DockingManager.remove]
	 * rather than [DockingManager.close] - the teardown is done, no listener should redo it.
	 */
	suspend fun closeAll(save: Boolean) {
		for (tab in DockingManager.windows.value) {
			val panel = tab.content as? EditorPanelDockableContent
			if (save && panel != null && panel.isModified && !savePanel(panel)) {
				Toast
					.makeText(
						activity,
						activity.getString(R.string.msg_floating_close_save_failed, panel.title),
						Toast.LENGTH_LONG,
					).show()
			}
			DockingManager.remove(tab.id)
			panel?.release()

			// A fallback, not the primary path: removing the tab makes the service's reconcile
			// dismiss the window, and dismiss() already runs onDestroyView. This covers the case
			// where no live window was there to dismiss -- the service not bound, or a tab removed
			// before its window was created -- so content holding resources is still released.
			// It follows that onDestroyView must be idempotent; the metrics carousel's unbind is.
			if (panel == null) {
				runCatching { tab.content.onDestroyView() }
					.onFailure { log.error("Failed to release floating content {}", tab.id, it) }
			}
		}
	}

	private suspend fun savePanel(panel: EditorPanelDockableContent): Boolean = trySave(panel.title, panel.isModified, panel::save)

	private fun onEvent(event: DockingEvent) {
		when (val content = event.content) {
			is EditorPanelDockableContent -> {
				activity.lifecycleScope.launch {
					if (!savePanel(content)) {
						// The window is already gone, so its edits go with it.
						showSaveFailed(activity, content.title)
					}
					content.release()
					if (event is DockingEvent.Redock) {
						bringIdeToFront()
						activity.openFile(content.file, null)
					}
				}
			}

			is PluginTabDockableContent -> {
				if (event is DockingEvent.Redock) {
					bringIdeToFront()
					activity.selectPluginTabById(content.tabId)
				}
			}

			is MetricsCarouselDockableContent -> {
				// onDestroyView has already unbound the controller from the window, so the editor
				// only has to put its own carousel back. Done for Close as well as Redock: closing
				// the window must not leave the editor showing "tap to bring them back" forever.
				if (event is DockingEvent.Redock) {
					bringIdeToFront()
				}
				activity.onFloatingMetricsCarouselGone()
			}
		}
	}

	private fun bringIdeToFront() {
		if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
			return
		}
		activity.startActivity(
			Intent(activity, activity.javaClass)
				.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
		)
	}

	private companion object {
		private const val MAX_UNDOCK_SAVES = 3
	}
}

/**
 * Runs [save], which throws when the write fails and returns `false` when it wrote nothing.
 *
 * @return `false` if something had to be written and was not. An unmodified file counts as saved.
 */
internal suspend fun trySave(
	name: String,
	isModified: Boolean,
	save: suspend () -> Boolean,
): Boolean =
	try {
		save() || !isModified
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		log.error("Failed to save '{}'", name, e)
		// Off-main: the report writes a file.
		if (isModified) withContext(Dispatchers.IO + NonCancellable) { Sentry.captureException(e) }
		false
	}

internal fun showSaveFailed(
	context: Context,
	name: String,
) {
	val message = context.getString(R.string.label_value, name, context.getString(R.string.save_failed))
	Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
}
