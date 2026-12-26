package org.appdevforall.codeonthego.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.databinding.DeleteProjectsItemBinding
import org.appdevforall.codeonthego.models.Checkable
import org.appdevforall.codeonthego.models.ProjectFile

class DeleteProjectListAdapter(
	private var projects: List<Checkable<ProjectFile>>,
	private val onSelectionChange: (Boolean) -> Unit,
	private val onCheckboxLongPress: () -> Boolean,
) : RecyclerView.Adapter<DeleteProjectListAdapter.ProjectViewHolder>() {
	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	): ProjectViewHolder {
		val binding =
			DeleteProjectsItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
		return ProjectViewHolder(binding)
	}

	override fun onBindViewHolder(
		holder: ProjectViewHolder,
		position: Int,
	) {
		holder.bind(projects[position])
	}

	override fun getItemCount(): Int = projects.size

	fun getSelectedProjects(): List<ProjectFile> = projects.filter { it.isChecked }.map { it.data }

	fun updateProjects(newProjects: List<Checkable<ProjectFile>>) {
		projects = newProjects
		notifyDataSetChanged()
	}

	private fun hasSelection(): Boolean = projects.any { it.isChecked }

	private fun renderDate(
		binding: DeleteProjectsItemBinding,
		project: ProjectFile,
	) {
		binding.projectDate.text = project.renderDateText(binding.root.context)
	}

	inner class ProjectViewHolder(
		private val binding: DeleteProjectsItemBinding,
	) : RecyclerView.ViewHolder(binding.root) {
		private val cardColor = binding.root.cardBackgroundColor
		private val nameColors = binding.projectName.textColors
		private val dateColors = binding.projectDate.textColors
		private val badgeBackground = binding.icon.background
		private val markedCardColor =
			MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorErrorContainer)
		private val markedTextColor =
			MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnErrorContainer)
		private val markedBadge =
			checkNotNull(AppCompatResources.getDrawable(binding.root.context, R.drawable.bg_project_marked_for_deletion))

		fun bind(item: Checkable<ProjectFile>) {
			val project = item.data

			binding.projectName.text = project.name
			renderDate(binding, project)

			binding.checkbox.visibility = View.VISIBLE
			showSelection(item)

			binding.root.setOnClickListener {
				item.isChecked = !item.isChecked
				showSelection(item)
				onSelectionChange(hasSelection())
			}

			binding.checkbox.setOnClickListener {
				binding.root.performClick()
			}

			binding.checkbox.setOnLongClickListener {
				onCheckboxLongPress()
			}
		}

		private fun showSelection(item: Checkable<ProjectFile>) {
			binding.checkbox.isChecked = item.isChecked
			if (item.isChecked) {
				binding.root.setCardBackgroundColor(markedCardColor)
				binding.projectName.setTextColor(markedTextColor)
				binding.projectDate.setTextColor(markedTextColor)
				binding.icon.text = ""
				binding.icon.background = markedBadge
			} else {
				binding.root.setCardBackgroundColor(cardColor)
				binding.projectName.setTextColor(nameColors)
				binding.projectDate.setTextColor(dateColors)
				binding.icon.text =
					item.data.name
						.take(2)
						.uppercase()
				binding.icon.background = badgeBackground
			}
		}
	}
}
