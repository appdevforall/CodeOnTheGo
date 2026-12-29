package org.appdevforall.codeonthego.editor.floating

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.security.InstantHide
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("InstantHideWindows")

/**
 * Mounts Instant Hide (ADFA-40) on [application] and connects it to the floating windows, which draw over
 * other apps: neither module knows the other. While armed they stay out of screenshots, and a three-finger
 * tap on one, or turning the phone face down while one shows, hides as on a screen of the app. A circle on
 * one wipes, if Instant Wipe (ADFA-6510) is on.
 *
 * A hide removes the windows, which would otherwise stay on top of the disguise. It uses remove, not close:
 * close emits DockingEvent.Close, which the editor answers by saving the panel, and a hide is not a save
 * point. Unsaved edits are dropped, as they are when the activity is finished. A real wipe (ADFA-6510) does
 * the same, `quiet`: it logs nothing.
 */
internal fun registerInstantHide(
	application: Application,
	scope: CoroutineScope,
	onConceal: (context: Context, quiet: Boolean) -> Unit = { _, _ -> },
	onReveal: (Context) -> Unit = {},
) {
	InstantHide.register(
		application,
		onSecure = { DockingManager.secure.value = it },
		onConceal = onConceal,
		onReveal = onReveal,
	) { _, quiet ->
		for (tab in DockingManager.windows.value) {
			DockingManager.remove(tab.id)
			val panel = tab.content as? EditorPanelDockableContent
			panel?.release()
			// Removing the tab makes the service dismiss its window, which releases the content; this
			// covers a window that was never created. onDestroyView is idempotent.
			if (panel == null) {
				runCatching { tab.content.onDestroyView() }
					.onFailure { if (!quiet) logger.error("Failed to release floating content {}", tab.id, it) }
			}
		}
	}
	DockingManager.touchFilter = InstantHide::floatingTouchFilter
	scope.launch { DockingManager.windows.collect { InstantHide.floatingWindowsShown(it.isNotEmpty()) } }
}
