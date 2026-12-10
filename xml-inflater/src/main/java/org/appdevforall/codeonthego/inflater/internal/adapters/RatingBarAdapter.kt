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

import android.widget.RatingBar
import org.appdevforall.codeonthego.annotations.inflater.ViewAdapter
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner
import org.appdevforall.codeonthego.annotations.uidesigner.IncludeInDesigner.Group.WIDGETS
import org.appdevforall.codeonthego.inflater.AttributeHandlerScope
import org.appdevforall.codeonthego.inflater.models.UiWidget
import org.appdevforall.codeonthego.resources.R.drawable
import org.appdevforall.codeonthego.resources.R.string

/**
 * Attribute adapter for [RatingBar].
 *
 * @author Deep Kr. Ghosh
 */
@ViewAdapter(RatingBar::class)
@IncludeInDesigner(group = WIDGETS)
open class RatingBarAdapter<T : RatingBar> : AbsSeekBarAdapter<T>() {
  override fun createAttrHandlers(create: (String, AttributeHandlerScope<T>.() -> Unit) -> Unit) {
    super.createAttrHandlers(create)
    create("isIndicator") { view.setIsIndicator(parseBoolean(value)) }
    create("numStars") { view.numStars = parseInteger(value) }
    create("rating") { view.rating = parseFloat(value) }
    create("stepSize") { view.stepSize = parseFloat(value) }
  }

  override fun createUiWidgets(): List<UiWidget> {
    return listOf(
      UiWidget(RatingBar::class.java, string.widget_rating_bar, drawable.ic_widget_rating_bar)
    )
  }
}
