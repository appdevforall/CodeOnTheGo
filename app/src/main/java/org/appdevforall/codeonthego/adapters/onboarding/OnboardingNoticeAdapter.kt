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

package org.appdevforall.codeonthego.adapters.onboarding

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.appdevforall.codeonthego.R

/** Shows [notice] as one row, or nothing. A row, so that it scrolls with the list at large font sizes. */
class OnboardingNoticeAdapter : RecyclerView.Adapter<OnboardingNoticeAdapter.ViewHolder>() {
	class ViewHolder(
		val textView: TextView,
	) : RecyclerView.ViewHolder(textView)

	var notice: CharSequence? = null
		set(value) {
			val before = itemCount
			field = value
			when {
				before == 0 && itemCount == 1 -> notifyItemInserted(0)
				before == 1 && itemCount == 0 -> notifyItemRemoved(0)
				before == 1 -> notifyItemChanged(0)
			}
		}

	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	): ViewHolder =
		ViewHolder(
			LayoutInflater.from(parent.context).inflate(R.layout.layout_onboarding_notice, parent, false) as TextView,
		)

	override fun onBindViewHolder(
		holder: ViewHolder,
		position: Int,
	) {
		holder.textView.text = notice
	}

	override fun getItemCount(): Int = if (notice == null) 0 else 1
}
