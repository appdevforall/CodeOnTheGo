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

package org.appdevforall.codeonthego.fragments

import android.app.Dialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import androidx.core.view.WindowInsetsCompat.Type.navigationBars
import androidx.core.view.WindowInsetsCompat.Type.statusBars
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.core.view.updatePadding
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.TransitionManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.transition.MaterialSharedAxis
import org.appdevforall.codeonthego.R.string
import org.appdevforall.codeonthego.activities.editor.HelpActivity
import org.appdevforall.codeonthego.adapters.RunTasksListAdapter
import org.appdevforall.codeonthego.databinding.LayoutRunTaskBinding
import org.appdevforall.codeonthego.databinding.LayoutRunTaskDialogBinding
import org.appdevforall.codeonthego.databinding.LayoutRunTaskRecentBinding
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.models.Checkable
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.tasks.executeAsync
import org.appdevforall.codeonthego.tasks.mainThreadHandler
import org.appdevforall.codeonthego.utils.SingleTextWatcher
import org.appdevforall.codeonthego.utils.applyLongPressRecursively
import org.appdevforall.codeonthego.utils.doOnApplyWindowInsets
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfo
import org.appdevforall.codeonthego.viewmodel.BuildViewModel
import org.appdevforall.codeonthego.viewmodel.RunTasksViewModel
import org.slf4j.LoggerFactory

/**
 * A bottom sheet dialog fragment to show UI which allows the users to select and execute Gradle
 * tasks from the initialized project.
 *
 * @author Akash Yadav
 */
class RunTasksDialogFragment : BottomSheetDialogFragment() {
	private lateinit var binding: LayoutRunTaskDialogBinding
	private lateinit var run: LayoutRunTaskBinding
	private val viewModel: RunTasksViewModel by viewModels()
	private val buildViewModel: BuildViewModel by activityViewModels()

	private val searchRunner =
		Runnable {
			viewModel.query = run.searchInput.editText
				?.text
				?.toString() ?: ""
		}

	companion object {
		private val log = LoggerFactory.getLogger(RunTasksDialogFragment::class.java)

		private const val CHILD_LOADING = 0
		private const val CHILD_TASKS = 1
		private const val CHILD_CONFIRMATION = 2
		private const val CHILD_PROJECT_NOT_INITIALIZED = 3

		// The minimum amount of time (in milliseconds) the adapter should wait after the query is
		// changed before starting any further filter request.
		// A too less value here will result in UI lags
		private const val SEARCH_DELAY = 500L
	}

	override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
		val dialog =
			object : BottomSheetDialog(requireContext(), theme) {
				override fun onAttachedToWindow() {
					super.onAttachedToWindow()
					findViewById<View>(com.google.android.material.R.id.container)?.apply {
						doOnApplyWindowInsets { view, insets, _, margins ->
							insets.getInsets(statusBars() or navigationBars()).apply {
								view.updateLayoutParams<MarginLayoutParams> { updateMargins(top = margins.top + top) }
								run.tasks.apply {
									updatePadding(bottom = bottom)
									clipToPadding = false
									clipChildren = false
								}
							}
						}
					}
				}
			}
		dialog.behavior.peekHeight = (getWindowHeight() * 0.7).toInt()
		return dialog
	}

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?,
	): View {
		this.binding = LayoutRunTaskDialogBinding.inflate(inflater, container, false)
		this.run = this.binding.run
		return binding.root
	}

	override fun onViewCreated(
		view: View,
		savedInstanceState: Bundle?,
	) {
		super.onViewCreated(view, savedInstanceState)
		viewModel.observeDisplayedChild(viewLifecycleOwner) {
			val transition =
				MaterialSharedAxis(MaterialSharedAxis.X, it > this.binding.flipper.displayedChild)
			TransitionManager.beginDelayedTransition(this.binding.root, transition)
			this.binding.flipper.displayedChild = it
		}

		viewModel.observeQuery(viewLifecycleOwner) { filterTasks(it) }

		viewModel.observeHelpNavigation(viewLifecycleOwner) { event ->
			event?.let {
				val intent =
					Intent(requireContext(), HelpActivity::class.java).apply {
						putExtra("CONTENT_KEY", it.url)
						putExtra("CONTENT_TITLE_KEY", it.title)
					}
				startActivity(intent)
				viewModel.onHelpNavigationHandled()
			}
		}

		run.searchInput.editText?.addTextChangedListener(
			object : SingleTextWatcher() {
				override fun afterTextChanged(s: Editable?) {
					mainThreadHandler.removeCallbacks(searchRunner)
					mainThreadHandler.postDelayed(searchRunner, SEARCH_DELAY)
				}
			},
		)

		binding.root.applyLongPressRecursively {
			TooltipManager.showIdeCategoryTooltip(
				context = requireContext(),
				anchorView = it,
				tag = TooltipTag.PROJECT_GRADLE_TASKS,
			)
			true
		}

		binding.exec.apply {
			setOnClickListener {
				if (viewModel.selected.isEmpty()) {
					requireActivity().flashInfo(getString(string.msg_err_select_tasks))
					return@setOnClickListener
				}

				if (viewModel.displayedChild == CHILD_TASKS) {
					binding.confirm.msg.text =
						getString(R.string.msg_tasks_to_run, viewModel.getSelectedTaskPaths())
					viewModel.displayedChild = CHILD_CONFIRMATION
					return@setOnClickListener
				}

				if (viewModel.displayedChild == CHILD_CONFIRMATION) {
					val buildService =
						Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
							?: run {
								log.error("Cannot find build service")
								return@setOnClickListener
							}

					if (!buildService.isToolingServerStarted()) {
						flashError(R.string.msg_tooling_server_unavailable)
						return@setOnClickListener
					}

					if (buildService.isBuildInProgress) {
						flashError(R.string.build_in_progress_warning)
						return@setOnClickListener
					}

					val toRun = viewModel.selected.toList()
					if (!buildViewModel.installsAnAppVariant(toRun)) {
						buildService.executeTasks(*toRun.toTypedArray())
					} else if (!buildViewModel.runTasks(toRun)) {
						flashError(R.string.build_in_progress_warning)
						return@setOnClickListener
					}
					BuildPreferences.addRecentGradleTasks(toRun)
					dismiss()
				}
			}
			setOnLongClickListener {
				TooltipManager.showIdeCategoryTooltip(
					context = requireContext(),
					anchorView = this,
					tag = TooltipTag.PROJECT_RUN_GRADLE_TASKS,
				)
				true
			}
		}

		binding.confirm.cancel.setOnClickListener { viewModel.displayedChild = CHILD_TASKS }

		viewModel.displayedChild = CHILD_LOADING

		executeAsync({
			val gradleBuild =
				IProjectManager.getInstance().gradleBuild
					?: return@executeAsync emptyList<Checkable<GradleModels.GradleTask>>()

			return@executeAsync gradleBuild.subProjectList
				.flatMap { it.taskList }
				.map {
					Checkable(false, it)
				}
		}) { tasks ->
			viewModel.tasks = tasks ?: emptyList()
			viewModel.displayedChild =
				if (viewModel.tasks.isNotEmpty()) CHILD_TASKS else CHILD_PROJECT_NOT_INITIALIZED

			showTasks()
		}
	}

	private fun showTasks() {
		val onCheckChanged = { item: Checkable<GradleModels.GradleTask> ->
			if (item.isChecked) {
				viewModel.select(item.data.path)
			} else {
				viewModel.deselect(item.data.path)
			}
		}
		val onClearRecent = {
			BuildPreferences.clearRecentGradleTasks()
			showTasks()
		}

		run.tasks.adapter =
			recentFirstAdapter(viewModel.tasks, BuildPreferences.recentGradleTasks, onClearRecent, onCheckChanged)
		filterTasks(viewModel.query)
	}

	private fun filterTasks(query: String) {
		val adapter = run.tasks.adapter as? ConcatAdapter ?: return
		adapter.adapters.filterIsInstance<RunTasksListAdapter>().forEach { it.filter(query) }
	}

	override fun onDestroyView() {
		mainThreadHandler.removeCallbacks(searchRunner)
		super.onDestroyView()
	}

	private fun getWindowHeight(): Int {
		val height =
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				activity
					?.windowManager
					?.currentWindowMetrics
					?.bounds
					?.height()!!
			} else {
				resources.displayMetrics.heightPixels
			}
		return height
	}
}

/** Lists the tasks in [recentTaskPaths] first, in that order, under a label and above a line. */
internal fun recentFirstAdapter(
	tasks: List<Checkable<GradleModels.GradleTask>>,
	recentTaskPaths: List<String>,
	onClearRecent: () -> Unit,
	onCheckChanged: (Checkable<GradleModels.GradleTask>) -> Unit,
): ConcatAdapter {
	val (recent, others) = tasks.partition { it.data.path in recentTaskPaths }
	val recentAdapter =
		RunTasksListAdapter(recent.sortedBy { recentTaskPaths.indexOf(it.data.path) }, onCheckChanged)
	val othersAdapter = RunTasksListAdapter(others, onCheckChanged)
	val label =
		SectionRowAdapter(recentAdapter) { parent ->
			val binding = LayoutRunTaskRecentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
			binding.clear.setOnClickListener { onClearRecent() }
			binding.root.applyLongPressRecursively {
				TooltipManager.showIdeCategoryTooltip(it.context, it, TooltipTag.PROJECT_GRADLE_TASKS)
				true
			}
			binding.root
		}
	val line =
		SectionRowAdapter(recentAdapter, othersAdapter) { parent ->
			MaterialDivider(parent.context).apply {
				layoutParams =
					RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
						val margin = parent.context.dpToPx(8f)
						updateMargins(top = margin, bottom = margin)
					}
			}
		}
	return ConcatAdapter(label, recentAdapter, line, othersAdapter)
}

/** A single row, present only while every one of [neighbors] has rows. */
private class SectionRowAdapter(
	private vararg val neighbors: RecyclerView.Adapter<*>,
	private val createView: (ViewGroup) -> View,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
	private var isShown = shouldShow()

	init {
		val observer =
			object : RecyclerView.AdapterDataObserver() {
				override fun onItemRangeInserted(
					positionStart: Int,
					itemCount: Int,
				) = update()

				override fun onItemRangeRemoved(
					positionStart: Int,
					itemCount: Int,
				) = update()
			}
		neighbors.forEach { it.registerAdapterDataObserver(observer) }
	}

	private fun shouldShow() = neighbors.all { it.itemCount > 0 }

	private fun update() {
		if (isShown == shouldShow()) return
		isShown = !isShown
		if (isShown) notifyItemInserted(0) else notifyItemRemoved(0)
	}

	override fun getItemCount() = if (isShown) 1 else 0

	override fun onCreateViewHolder(
		parent: ViewGroup,
		viewType: Int,
	) = object : RecyclerView.ViewHolder(createView(parent)) {}

	override fun onBindViewHolder(
		holder: RecyclerView.ViewHolder,
		position: Int,
	) = Unit
}
