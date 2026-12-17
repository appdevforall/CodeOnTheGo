package org.appdevforall.codeonthego.fragments.git.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.databinding.ItemGitFileChangeBinding
import org.appdevforall.codeonthego.git.core.models.ChangeType
import org.appdevforall.codeonthego.git.core.models.FileChange

class GitFileChangeAdapter(
	private val onFileClicked: (FileChange) -> Unit,
	private val onSelectionChanged: (Int) -> Unit = {},
	private val onResolveConflict: (FileChange) -> Unit = {},
) : ListAdapter<FileChange, GitFileChangeAdapter.ViewHolder>(DiffCallback()) {
	// Keep track of which files are selected to be committed
	private val _selectedFiles = mutableSetOf<String>()
	val selectedFiles: Set<String> get() = _selectedFiles

	// Conflicted files can't be staged, so they are excluded from "select all".
	private val selectablePaths: List<String>
		get() = currentList.filter { it.type != ChangeType.CONFLICTED }.map { it.path }

	/** True when every selectable (non-conflicted) file is currently selected. */
	fun areAllSelected(): Boolean = selectablePaths.isNotEmpty() && _selectedFiles.containsAll(selectablePaths)

	/** Select every non-conflicted file. */
	fun selectAll() {
		_selectedFiles.addAll(selectablePaths)
		notifyItemRangeChanged(0, itemCount)
		onSelectionChanged(_selectedFiles.size)
	}

	/** Clear the entire selection. */
	fun clearSelection() {
		_selectedFiles.clear()
		notifyItemRangeChanged(0, itemCount)
		onSelectionChanged(_selectedFiles.size)
	}

	override fun onCurrentListChanged(
		previousList: List<FileChange>,
		currentList: List<FileChange>,
	) {
		super.onCurrentListChanged(previousList, currentList)
		// Drop selections for files that are no longer in the change set so they
		// aren't committed and don't skew areAllSelected()/the commit button.
		val currentPaths = currentList.mapTo(HashSet()) { it.path }
		if (_selectedFiles.retainAll(currentPaths)) {
			notifyItemRangeChanged(0, itemCount)
			onSelectionChanged(_selectedFiles.size)
		}
	}

	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	): ViewHolder {
		val binding =
			ItemGitFileChangeBinding.inflate(
				LayoutInflater.from(parent.context),
				parent,
				false,
			)
		return ViewHolder(binding)
	}

	override fun onBindViewHolder(
		holder: ViewHolder,
		position: Int,
	) {
		val change = getItem(position)
		holder.bind(change)
	}

	inner class ViewHolder(
		private val binding: ItemGitFileChangeBinding,
	) : RecyclerView.ViewHolder(binding.root) {
		init {
			itemView.setOnClickListener {
				val pos = bindingAdapterPosition
				if (pos != RecyclerView.NO_POSITION) {
					onFileClicked(getItem(pos))
				}
			}

			binding.btnMarkResolved.setOnClickListener {
				val pos = bindingAdapterPosition
				if (pos != RecyclerView.NO_POSITION) {
					onResolveConflict(getItem(pos))
				}
			}
		}

		fun bind(change: FileChange) {
			val isRenamed = change.type == ChangeType.RENAMED && !change.oldPath.isNullOrBlank()
			binding.filePath.text =
				if (isRenamed) {
					"${change.oldPath} -> ${change.path}"
				} else {
					change.path
				}

			val isConflicted = change.type == ChangeType.CONFLICTED

			// Clear listener before setting state to avoid recursive/accidental calls during binding
			binding.checkbox.setOnCheckedChangeListener(null)

			binding.checkbox.apply {
				isEnabled = !isConflicted
				visibility = if (isConflicted) View.INVISIBLE else View.VISIBLE
			}
			binding.btnMarkResolved.visibility = if (isConflicted) View.VISIBLE else View.GONE

			// Ensure conflicted files are never in selectedFiles
			if (isConflicted && _selectedFiles.remove(change.path)) {
				onSelectionChanged(_selectedFiles.size)
			}

			binding.checkbox.isChecked = _selectedFiles.contains(change.path)

			// Re-set the listener after the state is initialized
			binding.checkbox.setOnCheckedChangeListener { _, isChecked ->
				val pos = bindingAdapterPosition
				if (pos == RecyclerView.NO_POSITION) return@setOnCheckedChangeListener

				val changeAtPos = getItem(pos)
				// Conflicted files should not be selectable
				if (changeAtPos.type == ChangeType.CONFLICTED) {
					binding.checkbox.isChecked = false
					return@setOnCheckedChangeListener
				}

				if (isChecked) {
					_selectedFiles.add(changeAtPos.path)
				} else {
					_selectedFiles.remove(changeAtPos.path)
				}
				onSelectionChanged(_selectedFiles.size)
			}

			val contentAlpha = if (isConflicted) 0.5f else 1.0f
			binding.filePath.alpha = contentAlpha
			binding.statusIcon.alpha = contentAlpha
			binding.root.alpha = 1.0f

			val (imageRes, descRes) =
				when (change.type) {
					ChangeType.ADDED -> R.drawable.ic_file_added to R.string.desc_file_added
					ChangeType.MODIFIED -> R.drawable.ic_file_modified to R.string.desc_file_modified
					ChangeType.DELETED -> R.drawable.ic_file_deleted to R.string.desc_file_deleted
					ChangeType.UNTRACKED -> R.drawable.ic_file_added to R.string.desc_file_untracked
					ChangeType.RENAMED -> R.drawable.ic_file_renamed to R.string.desc_file_renamed
					ChangeType.CONFLICTED -> R.drawable.ic_file_conflicted to R.string.desc_file_conflicted
				}
			binding.statusIcon.apply {
				setImageResource(imageRes)
				contentDescription = binding.root.context.getString(descRes)
			}
		}
	}

	class DiffCallback : DiffUtil.ItemCallback<FileChange>() {
		override fun areItemsTheSame(
			oldItem: FileChange,
			newItem: FileChange,
		): Boolean = oldItem.path == newItem.path

		override fun areContentsTheSame(
			oldItem: FileChange,
			newItem: FileChange,
		): Boolean = oldItem == newItem
	}
}
