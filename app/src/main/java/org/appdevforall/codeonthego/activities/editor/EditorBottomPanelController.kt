package org.appdevforall.codeonthego.activities.editor

import com.google.android.material.bottomsheet.BottomSheetBehavior
import org.appdevforall.codeonthego.commands.BottomPanelController
import org.appdevforall.codeonthego.viewmodel.BottomSheetViewModel

/**
 * [BottomPanelController] for the editor's bottom sheet.
 *
 * @param viewModel Holds the sheet state the activity renders.
 */
internal class EditorBottomPanelController(
	private val viewModel: BottomSheetViewModel,
) : BottomPanelController {
	override fun isExpandedOn(tab: Int): Boolean =
		viewModel.sheetBehaviorState == BottomSheetBehavior.STATE_EXPANDED && viewModel.currentTab == tab

	override fun expand(tab: Int) {
		viewModel.setSheetState(BottomSheetBehavior.STATE_EXPANDED, tab)
	}

	override fun collapse() {
		viewModel.setSheetState(sheetState = BottomSheetBehavior.STATE_COLLAPSED)
	}
}
