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

package org.appdevforall.codeonthego.inflater.internal.adapters

import android.widget.ViewAnimator
import org.appdevforall.codeonthego.annotations.inflater.ViewAdapter
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner.Group.LAYOUTS
import org.appdevforall.codeonthego.inflater.AttributeHandlerScope
import org.appdevforall.codeonthego.inflater.models.UiWidget
import org.appdevforall.codeonthego.resources.R

/**
 * View adapter for [ViewAnimator].
 *
 * @author Deep Kr. Ghosh
 */
@ViewAdapter(ViewAnimator::class)
@IncludeInDesigner(group = LAYOUTS)
open class ViewAnimatorAdapter<T : ViewAnimator> : FrameLayoutAdapter<T>() {

  override fun createAttrHandlers(create: (String, AttributeHandlerScope<T>.() -> Unit) -> Unit) {
    super.createAttrHandlers(create)
    create("animateFirstView") { view.animateFirstView = parseBoolean(value, false) }
  }

  override fun createUiWidgets(): List<UiWidget> {
    return listOf(
      UiWidget(
        ViewAnimator::class.java,
        R.string.widget_viewanimator,
        R.drawable.ic_widget_viewanimator
      )
    )
  }
}
