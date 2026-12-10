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

import android.widget.HorizontalScrollView
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner.Group.LAYOUTS
import org.appdevforall.codeonthego.inflater.AttributeHandlerScope
import org.appdevforall.codeonthego.inflater.IView
import org.appdevforall.codeonthego.inflater.IViewGroup
import org.appdevforall.codeonthego.inflater.models.UiWidget
import org.appdevforall.codeonthego.resources.R

/**
 * View adapter for [HorizontalScrollView].
 *
 * @author Akash Yadav
 */
@org.appdevforall.codeonthego.annotations.inflater.ViewAdapter(
  HorizontalScrollView::class)
@IncludeInDesigner(group = LAYOUTS)
open class HorizontalScrollViewAdapter<T : HorizontalScrollView> :
  FrameLayoutAdapter<T>() {

  override fun createAttrHandlers(
    create: (String, AttributeHandlerScope<T>.() -> Unit) -> Unit
  ) {
    super.createAttrHandlers(create)
    create("fillViewPort") { view.isFillViewport = parseBoolean(value, false) }
  }

  override fun createUiWidgets(): List<UiWidget> {
    return listOf(UiWidget(HorizontalScrollView::class.java,
      R.string.widget_horizontal_scrollview,
      R.drawable.ic_widget_horizontal_scroll_view))
  }

  override fun canAcceptChild(view: IViewGroup, child: IView?, name: String
  ): Boolean {
    // scrollview can have only one child
    return view.childCount == 0
  }
}
