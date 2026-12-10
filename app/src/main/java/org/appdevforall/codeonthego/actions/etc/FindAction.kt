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

package org.appdevforall.codeonthego.actions.etc

import android.content.Context
import androidx.core.content.ContextCompat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.EditorActivityAction
import org.appdevforall.codeonthego.actions.build.AbstractCancellableRunAction.Companion.isBuildInProgress
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.resources.R

/** @author Akash Yadav */
class FindAction() : EditorActivityAction() {

    override var requiresUIThread: Boolean = true
    override var order: Int = 0
    override fun retrieveTooltipTag(isReadOnlyContext: Boolean): String {
        return TooltipTag.EDITOR_TOOLBAR_FIND
    }
    
    constructor(context: Context, order: Int) : this() {
        this.label = context.getString(R.string.menu_find)
        this.icon = ContextCompat.getDrawable(context, R.drawable.ic_search)
        this.order = order
    }

    override val id: String = "ide.editor.find"

    override fun prepare(data: ActionData) {
        super.prepare(data)
        enabled = data.getActivity().isBuildInProgress().not()
    }

    override suspend fun execAction(data: ActionData): Boolean {
        val context = data.getActivity() ?: return false
        val dialog = context.findActionDialog(data)

        return run {
            dialog.show()
            true
        }
    }
}
