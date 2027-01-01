package org.appdevforall.codeonthego.idetooltips

import android.view.View
import android.widget.PopupWindow
import java.lang.ref.WeakReference

/**
 * The tooltip on screen and the root view of the window it was shown over.
 *
 * A window's owner dismisses the tooltip over its window here before removing the window: the
 * popup's listeners hold its anchor, so a tooltip left open keeps the removed window's views in
 * memory (ADFA-7743). This is apart from [TooltipManager], whose initializer dereferences
 * `Environment.DOC_DB`, which the app sets only at startup, so an owner can call it, and be tested,
 * without loading that class.
 * Both references are weak; [TooltipManager] owns the popup.
 * Main thread only: the fields here are not synchronized, and a popup must be dismissed there.
 */
object ActiveTooltip {
	private var popup: WeakReference<PopupWindow>? = null
	private var anchorRoot: WeakReference<View>? = null

	/** Records [popup] as the tooltip on screen, shown over [anchorView]'s window. */
	fun shown(
		popup: PopupWindow,
		anchorView: View,
	) {
		this.popup = WeakReference(popup)
		anchorRoot = WeakReference(anchorView.rootView)
	}

	/** Forgets [popup] once it is dismissed, however that happened, if it is the tooltip recorded here. */
	fun dismissed(popup: PopupWindow) {
		if (this.popup?.get() !== popup) return
		this.popup = null
		anchorRoot = null
	}

	/** Dismisses the tooltip on screen if it was shown over the window whose root view is [root]. */
	fun dismissOver(root: View) {
		if (anchorRoot?.get() !== root) return
		val shown = popup?.get()
		popup = null
		anchorRoot = null
		shown?.dismiss()
	}
}
