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

package org.appdevforall.codeonthego.inflater.models

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.updatePaddingRelative
import org.appdevforall.codeonthego.inflater.IView
import org.appdevforall.codeonthego.inflater.IViewGroup
import org.appdevforall.codeonthego.inflater.internal.LayoutFile
import org.appdevforall.codeonthego.inflater.internal.ViewGroupImpl
import org.appdevforall.codeonthego.inflater.internal.ViewImpl
import org.appdevforall.codeonthego.inflater.internal.utils.ViewFactory
import org.appdevforall.codeonthego.inflater.internal.utils.ViewFactory.generateLayoutParams
import org.appdevforall.codeonthego.inflater.utils.lookupComponentFactory
import org.appdevforall.codeonthego.inflater.viewAdapter
import org.appdevforall.codeonthego.utils.dpToPx

open class UiWidget(
	val name: String,
	@param:StringRes val label: Int,
	@param:DrawableRes val icon: Int,
) {
	constructor(
		klass: Class<out View>,
		@StringRes label: Int,
		@DrawableRes icon: Int,
	) : this(klass.name, label, icon)

	/**
	 * Creates an [IView] for this widget.
	 *
	 * @param context The context that will be used for creating (View)[android.view.View] instance.
	 * @param layoutFile The layout file that is being edited.
	 */
	open fun createView(
		context: Context,
		parent: ViewGroup,
		layoutFile: LayoutFile,
	): IView {
		val v = ViewFactory.createViewInstance(name, context)

		val view: IView = createView(layoutFile, v)

		(view as? IViewGroup)?.apply {
			val dp8 = context.dpToPx(8f)
			this.view.updatePaddingRelative(start = dp8, top = dp8, end = dp8, bottom = dp8)
		}

		view.view.layoutParams = generateLayoutParams(parent)
		val adapter =
			view.viewAdapter
				?: throw IllegalStateException("No attribute adapter found for '${view.name}'")
		adapter.applyBasic(view)
		return view
	}

	private fun createView(
		layoutFile: LayoutFile,
		v: View,
	) = (
		lookupComponentFactory()?.createView(layoutFile, name, v)
			?: if (v is ViewGroup) {
				ViewGroupImpl(layoutFile, name, v)
			} else {
				ViewImpl(layoutFile, name, v)
			}
	)

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is UiWidget) return false

		if (name != other.name) return false
		if (label != other.label) return false
		if (icon != other.icon) return false

		return true
	}

	override fun hashCode(): Int {
		var result = name.hashCode()
		result = 31 * result + label
		result = 31 * result + icon
		return result
	}

	override fun toString(): String = "UiWidget(name='$name', label=$label, icon=$icon)"
}
