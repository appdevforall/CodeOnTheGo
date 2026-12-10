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

package org.appdevforall.codeonthego.fragments.sidebar

import android.os.Bundle
import android.view.View
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.databinding.FragmentEditorSidebarBinding
import org.appdevforall.codeonthego.fragments.FragmentWithBinding
import org.appdevforall.codeonthego.idetooltips.TooltipCategory
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.utils.EditorSidebarActions

/**
 * Fragment for showing the default items in the editor activity's sidebar.
 *
 * @author Akash Yadav
 */
class EditorSidebarFragment : FragmentWithBinding<FragmentEditorSidebarBinding>(
  FragmentEditorSidebarBinding::inflate
) {

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    EditorSidebarActions.setup(this)
  }

  fun setupTooltip(
    view: View,
    tooltipTag: String,
    category: String = TooltipCategory.CATEGORY_IDE,
  ) {
    (requireActivity() as? EditorHandlerActivity)?.let { activity ->
      view.setOnLongClickListener { view ->
        TooltipManager.showTooltip(
          context = view.context,
          anchorView = view,
          category = category,
          tag = tooltipTag,
        )
        true
      }
    }
  }

  /**
   * Get the (nullable) binding object for this fragment.
   */
  internal fun getBinding() = _binding
}
