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
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity

/**
 * Closes all opened files except the selected one.
 *
 * @author Akash Yadav
 */
class CloseOtherFilesAction(context: Context, override val order: Int) : FileTabAction() {

  override val id: String = "ide.editor.fileTab.close.others"

  init {
    label = context.getString(R.string.action_closeOthers)
    icon = ContextCompat.getDrawable(context, R.drawable.ic_close_others)
  }

  override fun EditorHandlerActivity.doAction(data: ActionData): Boolean {
    closeOthers()
    return true
  }
}
