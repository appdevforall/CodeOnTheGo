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

package org.appdevforall.codeonthego.actions.file

import android.content.Context
import androidx.core.content.ContextCompat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.EditorRelatedAction
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.resources.R

/**
 * Action that formats the code in the editor.
 *
 * @author Akash Yadav
 */
class FormatCodeAction(context: Context, override val order: Int) : EditorRelatedAction() {
  override val id: String = "ide.editor.code.text.format"
  override var location: ActionItem.Location = ActionItem.Location.EDITOR_TEXT_ACTIONS
  override fun retrieveTooltipTag(isReadOnlyContext: Boolean) =
    TooltipTag.EDITOR_TOOLBAR_FORMAT_CODE

  init {
    label = context.getString(R.string.title_format_code)
    icon = ContextCompat.getDrawable(context, R.drawable.ic_format_code)
  }

  override suspend fun execAction(data: ActionData): Any {
    val editor = data.getEditor()!!
    val cursor = editor.text.cursor

    if (cursor.isSelected) {
      editor.formatCodeAsync(cursor.left(), cursor.right())
    } else {
      editor.formatCodeAsync()
    }
    return true
  }
}
