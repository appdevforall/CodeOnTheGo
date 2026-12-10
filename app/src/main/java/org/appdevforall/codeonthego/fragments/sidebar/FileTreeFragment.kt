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
package org.appdevforall.codeonthego.fragments.sidebar

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.view.WindowInsetsCompat.Type.statusBars
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.adapters.FileSearchAdapter
import org.appdevforall.codeonthego.adapters.viewholders.FileTreeViewHolder
import org.appdevforall.codeonthego.databinding.LayoutEditorFileTreeBinding
import org.appdevforall.codeonthego.dnd.FileDragError
import org.appdevforall.codeonthego.dnd.FileDragResult
import org.appdevforall.codeonthego.dnd.FileDragStarter
import org.appdevforall.codeonthego.eventbus.events.filetree.FileClickEvent
import org.appdevforall.codeonthego.eventbus.events.filetree.FileLongClickEvent
import org.appdevforall.codeonthego.eventbus.events.filetree.PluginFilesChangedEvent
import org.appdevforall.codeonthego.events.CollapseTreeNodeRequestEvent
import org.appdevforall.codeonthego.events.ExpandTreeNodeRequestEvent
import org.appdevforall.codeonthego.events.ListProjectFilesRequestEvent
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.resources.R.drawable
import org.appdevforall.codeonthego.tasks.TaskExecutor.executeAsync
import org.appdevforall.codeonthego.tasks.callables.FileTreeCallable
import org.appdevforall.codeonthego.tasks.callables.FileTreeCallable.SortFileName
import org.appdevforall.codeonthego.tasks.callables.FileTreeCallable.SortFolder
import org.appdevforall.codeonthego.utils.FileMatch
import org.appdevforall.codeonthego.utils.KeyboardUtils
import org.appdevforall.codeonthego.utils.doOnApplyWindowInsets
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.viewmodel.EditorViewModel
import org.appdevforall.codeonthego.viewmodel.FileSearchUiState
import org.appdevforall.codeonthego.viewmodel.FileSearchViewModel
import org.appdevforall.codeonthego.viewmodel.FileTreeViewModel
import com.unnamed.b.atv.model.TreeNode
import com.unnamed.b.atv.model.TreeNode.TreeNodeClickListener
import com.unnamed.b.atv.model.TreeNode.TreeNodeLongClickListener
import com.unnamed.b.atv.view.AndroidTreeView
import kotlinx.coroutines.launch
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode.MAIN
import java.io.File
import java.util.Arrays

class FileTreeFragment :
	BottomSheetDialogFragment(),
	TreeNodeClickListener,
	TreeNodeLongClickListener,
	TreeNode.TreeNodeDragListener {
	private var binding: LayoutEditorFileTreeBinding? = null
	private var fileTreeView: AndroidTreeView? = null

	// Root of the current tree; used to walk expanded nodes on refresh.
	private var treeRoot: TreeNode? = null

	private val pluginRefreshRunnable =
		Runnable {
			if (isVisible && context != null) {
				refreshExpandedNodes()
			}
		}

	private val viewModel by viewModels<FileTreeViewModel>(ownerProducer = { requireActivity() })
	private val searchViewModel by viewModels<FileSearchViewModel>()
	private val editorViewModel by activityViewModels<EditorViewModel>()
	private var searchAdapter: FileSearchAdapter? = null
	private val fileDragStarter by lazy(LazyThreadSafetyMode.NONE) {
		FileDragStarter(requireContext())
	}

	@Suppress("ktlint:standard:backing-property-naming")
	private var _dropController: FileTreeDropController? = null
	private val dropController: FileTreeDropController
		get() {
			if (_dropController == null) {
				_dropController =
					FileTreeDropController(
						activity = requireActivity(),
						onDropCompleted = ::onExternalDropCompleted,
						onDropFailed = ::flashError,
					)
			}
			return _dropController!!
		}

	private val externalDropHandler: FileTreeViewHolder.ExternalDropHandler
		get() = dropController.nodeBinder

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?,
	): View {
		if (!EventBus.getDefault().isRegistered(this)) {
			EventBus.getDefault().register(this)
		}

		binding = LayoutEditorFileTreeBinding.inflate(inflater, container, false)
		binding?.root?.doOnApplyWindowInsets { view, insets, _, _ ->
			insets
				.getInsets(statusBars())
				.apply { view.updatePadding(top = top + view.context.dpToPx(8f)) }
		}
		return binding!!.root
	}

	override fun onViewCreated(
		view: View,
		savedInstanceState: Bundle?,
	) {
		super.onViewCreated(view, savedInstanceState)
		setupSearch()
		listProjectFiles()
	}

	override fun onDestroyView() {
		super.onDestroyView()
		EventBus.getDefault().unregister(this)

		binding?.root?.removeCallbacks(pluginRefreshRunnable)
		saveTreeState()

		binding = null
		searchAdapter = null
		fileTreeView = null
		treeRoot = null
		_dropController = null
	}

	private fun setupSearch() {
		val binding = binding!!
		val adapter = FileSearchAdapter(::openSearchMatch)
		searchAdapter = adapter
		binding.searchResultsList.adapter = adapter
		binding.searchInput.doAfterTextChanged { searchViewModel.onQueryChanged(it?.toString().orEmpty()) }
		binding.searchInput.setOnEditorActionListener { _, actionId, event ->
			val isEnter = actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER
			if (isEnter && event?.action != KeyEvent.ACTION_UP) {
				openFilesForEnter()
			}
			isEnter
		}

		viewLifecycleOwner.lifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				launch { searchViewModel.isSearchOpen.collect { binding.searchLayout.isVisible = it } }
				launch { editorViewModel.fileSearchRequests.collect { openSearch() } }
				searchViewModel.uiState.collect(::renderSearch)
			}
		}
	}

	/** Whether the file search is open; false while this fragment has no view. */
	val isSearchOpen: Boolean
		get() = binding != null && searchViewModel.isSearchOpen.value

	fun toggleSearch() {
		if (searchViewModel.isSearchOpen.value) closeSearch() else openSearch()
	}

	/** Opens the file search and focuses its input. */
	fun openSearch() {
		val searchInput = binding?.searchInput ?: return
		searchViewModel.openSearch()
		searchInput.post {
			searchInput.requestFocus()
			KeyboardUtils.showSoftInput(searchInput)
		}
	}

	/** Closes the file search and clears its query. */
	fun closeSearch() {
		val searchInput = binding?.searchInput ?: return
		searchViewModel.closeSearch()
		searchInput.text?.clear()
		KeyboardUtils.hideSoftInput(searchInput)
	}

	private fun renderSearch(state: FileSearchUiState) {
		val binding = binding ?: return
		val isSearching = state !is FileSearchUiState.Inactive
		binding.treeContainer.isVisible = !isSearching
		binding.searchResults.isVisible = isSearching

		when (state) {
			FileSearchUiState.Inactive -> {
				searchAdapter?.submitList(emptyList())
			}

			is FileSearchUiState.InvalidPattern -> {
				binding.searchStatus.text = getString(R.string.msg_file_search_invalid_pattern, state.reason)
				searchAdapter?.submitList(emptyList())
			}

			is FileSearchUiState.Results -> {
				binding.searchStatus.text = searchStatus(state)
				searchAdapter?.submitList(state.matches) { binding.searchResultsList.scrollToPosition(0) }
			}
		}
	}

	private fun searchStatus(state: FileSearchUiState.Results): String =
		when {
			state.matches.isEmpty() -> {
				getString(R.string.msg_file_search_no_matches)
			}

			!state.isGlob -> {
				getString(R.string.msg_file_search_enter_opens, state.filesOpenedByEnter.single().name)
			}

			state.exceedsOpenLimit -> {
				getString(
					R.string.msg_file_search_too_many,
					state.matches.size,
					FileSearchUiState.Results.MAX_FILES_OPENED_AT_ONCE,
				)
			}

			else -> {
				resources.getQuantityString(R.plurals.msg_file_search_enter_opens_all, state.matches.size, state.matches.size)
			}
		}

	private fun openFilesForEnter() {
		val state = searchViewModel.uiState.value as? FileSearchUiState.Results ?: return
		openFiles(state.filesOpenedByEnter)
	}

	private fun openSearchMatch(match: FileMatch) {
		val state = searchViewModel.uiState.value as? FileSearchUiState.Results ?: return
		openFiles(listOf(state.fileOf(match)))
	}

	private fun openFiles(files: List<File>) {
		if (files.isEmpty()) {
			return
		}
		KeyboardUtils.hideSoftInput(binding!!.searchInput)
		files.forEach(::postFileClick)
	}

	private fun postFileClick(file: File) {
		val event = FileClickEvent(file)
		event.put(Context::class.java, requireContext())
		EventBus.getDefault().post(event)
	}

	fun saveTreeState() {
		viewModel.saveState(fileTreeView)
	}

	override fun onClick(
		node: TreeNode,
		value: Any,
	) {
		val file = value as File
		if (!file.exists()) {
			return
		}
		if (file.isDirectory) {
			if (node.isExpanded) {
				collapseNode(node)
			} else {
				setLoading(node)
				listNode(node) { expandNode(node) }
			}
		}
		postFileClick(file)
	}

	private fun updateChevron(node: TreeNode) {
		if (node.viewHolder is FileTreeViewHolder) {
			(node.viewHolder as FileTreeViewHolder).updateChevron(node.isExpanded)
		}
	}

	private fun expandNode(
		node: TreeNode,
		animate: Boolean = true,
	) {
		if (fileTreeView == null) {
			return
		}
		if (animate) {
			TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds())
		}
		fileTreeView!!.expandNode(node)
		updateChevron(node)
	}

	private fun collapseNode(
		node: TreeNode,
		animate: Boolean = true,
		includeSubnodes: Boolean = false,
	) {
		if (fileTreeView == null) {
			return
		}
		if (animate) {
			TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds())
		}
		fileTreeView!!.collapseNode(node, includeSubnodes)
		updateChevron(node)
	}

	private fun setLoading(node: TreeNode) {
		if (node.viewHolder is FileTreeViewHolder) {
			(node.viewHolder as FileTreeViewHolder).setLoading(true)
		}
	}

	private fun listNode(
		node: TreeNode,
		onListed: () -> Unit,
	) {
		val safeContext = context ?: return
		val safeDropHandler = externalDropHandler

		node.children.clear()
		node.isExpanded = false
		executeAsync({
			listFilesForNode(
				node.value.listFiles() ?: return@executeAsync null,
				node,
				safeContext,
				safeDropHandler,
			)
			var temp = node
			while (temp.size() == 1) {
				temp = temp.childAt(0)
				if (!temp.value.isDirectory) {
					break
				}
				listFilesForNode(
					temp.value.listFiles() ?: continue,
					temp,
					safeContext,
					safeDropHandler,
				)
				temp.isExpanded = true
			}
			null
		}) {
			onListed()
		}
	}

	private fun listFilesForNode(
		files: Array<File>,
		parent: TreeNode,
		context: Context,
		dropHandler: FileTreeViewHolder.ExternalDropHandler,
	) {
		Arrays.sort(files, SortFileName())
		Arrays.sort(files, SortFolder())
		for (file in files) {
			parent.addChild(createFileNode(file, context, dropHandler), false)
		}
	}

	private fun createFileNode(
		file: File,
		context: Context,
		dropHandler: FileTreeViewHolder.ExternalDropHandler,
	): TreeNode =
		TreeNode(file).apply {
			viewHolder = FileTreeViewHolder(context, dropHandler)
		}

	override fun onLongClick(
		node: TreeNode,
		value: Any,
	): Boolean {
		val event = FileLongClickEvent((value as File))
		event.put(Context::class.java, requireContext())
		event.put(TreeNode::class.java, node)
		EventBus.getDefault().post(event)
		return true
	}

	override fun onStartDrag(
		node: TreeNode,
		value: Any,
	) {
		val file = value as? File ?: return
		val sourceView = node.viewHolder?.view ?: return

		when (val result = fileDragStarter.startDrag(sourceView, file)) {
			FileDragResult.Started -> {
				Unit
			}

			is FileDragResult.Failed -> {
				val message =
					when (result.error) {
						FileDragError.FileNotFound -> getString(R.string.msg_file_tree_drag_file_not_found)
						FileDragError.NotAFile -> getString(R.string.msg_file_tree_drag_not_a_file)
						FileDragError.SystemRejected -> getString(R.string.msg_file_tree_drag_failed)
						is FileDragError.Exception -> getString(R.string.msg_file_tree_drag_error)
					}
				flashError(message)
			}
		}
	}

	@Suppress("unused", "UNUSED_PARAMETER")
	@Subscribe(threadMode = MAIN)
	fun onGetListFilesRequested(event: ListProjectFilesRequestEvent?) {
		if (!isVisible || context == null) {
			return
		}
		listProjectFiles()
	}

	@Suppress("unused", "UNUSED_PARAMETER")
	@Subscribe(threadMode = MAIN)
	fun onPluginFilesChanged(event: PluginFilesChangedEvent) {
		if (!isVisible || context == null) {
			return
		}
		val root = binding?.root ?: return
		// Debounce bursts of writes into a single refresh.
		root.removeCallbacks(pluginRefreshRunnable)
		root.postDelayed(pluginRefreshRunnable, PLUGIN_REFRESH_DEBOUNCE_MS)
	}

	@Suppress("unused")
	@Subscribe(threadMode = MAIN)
	fun onGetExpandTreeNodeRequest(event: ExpandTreeNodeRequestEvent) {
		if (!isVisible || context == null) {
			return
		} else {
			event.node
		}
		expandNode(event.node)
	}

	@Suppress("unused")
	@Subscribe(threadMode = MAIN)
	fun onGetCollapseTreeNodeRequest(event: CollapseTreeNodeRequestEvent) {
		if (!isVisible || context == null) {
			return
		} else {
			event.node
		}
		collapseNode(event.node, event.includeSubnodes)

		setLoading(event.node)
		listNode(event.node) { expandNode(event.node) }
	}

	fun listProjectFiles() {
		if (binding == null) {
			// Fragment has been destroyed
			return
		}
		val projectDirPath = IProjectManager.getInstance().projectDirPath
		val projectDir = File(projectDirPath)
		val rootNode = TreeNode(File(""))
		rootNode.viewHolder = FileTreeViewHolder(requireContext(), externalDropHandler)

		val projectRoot = TreeNode.root(projectDir)
		projectRoot.viewHolder = FileTreeViewHolder(context, externalDropHandler)
		rootNode.addChild(projectRoot, false)
		treeRoot = rootNode

		binding!!.horizontalCroll.visibility = View.GONE
		binding!!.horizontalCroll.visibility = View.VISIBLE
		executeAsync(FileTreeCallable(context, projectRoot, projectDir, externalDropHandler)) {
			if (binding == null) {
				// Fragment has been destroyed
				return@executeAsync
			}
			binding!!.horizontalCroll.visibility = View.VISIBLE
			binding!!.loading.visibility = View.GONE
			val tree = createTreeView(rootNode)
			if (tree != null) {
				tree.setUseAutoToggle(false)
				tree.setDefaultNodeClickListener(this@FileTreeFragment)
				tree.setDefaultNodeLongClickListener(this@FileTreeFragment)
				binding!!.horizontalCroll.removeAllViews()
				val view = tree.view
				binding!!.horizontalCroll.addView(view)
				dropController.bindRootTarget(binding!!.horizontalCroll, projectDir)

				view.post { tryRestoreState(rootNode) }
			}
		}
	}

	/**
	 * Re-lists expanded folders whose on-disk contents changed, so plugin-created
	 * files appear without a manual refresh.
	 */
	fun refreshExpandedNodes() {
		if (binding == null || context == null) return

		treeRoot?.let(::refreshChangedDirectories)
	}

	private fun refreshChangedDirectories(node: TreeNode) {
		node.children.forEach { child ->
			val file = child.value ?: return@forEach

			if (!file.isDirectory || !child.isExpanded) {
				return@forEach
			}

			if (!hasDirectoryContentsChanged(child)) {
				refreshChangedDirectories(child)
				return@forEach
			}

			val expandedPaths = hashSetOf<String>()
			collectExpandedPaths(child, expandedPaths)
			relistPreservingExpansion(child, expandedPaths)
		}
	}

	private fun collectExpandedPaths(
		node: TreeNode,
		into: MutableSet<String>,
	) {
		for (child in node.children) {
			val file = child.value ?: continue
			if (file.isDirectory && child.isExpanded) {
				into.add(file.absolutePath)
				collectExpandedPaths(child, into)
			}
		}
	}

	private fun relistPreservingExpansion(
		node: TreeNode,
		expandedPaths: Set<String>,
	) {
		listNode(node) {
			expandNode(node, false)
			for (child in node.children) {
				val file = child.value ?: continue
				if (file.isDirectory && file.absolutePath in expandedPaths) {
					relistPreservingExpansion(child, expandedPaths)
				}
			}
		}
	}

	private fun hasDirectoryContentsChanged(node: TreeNode): Boolean {
		val displayed = node.children.mapNotNull { it.value?.name }.toHashSet()
		val files = node.value.listFiles() ?: return displayed.isNotEmpty()
		if (files.size != displayed.size) {
			return true
		}

		return files.any { it.name !in displayed }
	}

	private fun createTreeView(node: TreeNode): AndroidTreeView? =
		if (context == null) {
			null
		} else {
			AndroidTreeView(context, node, drawable.bg_ripple).also {
				fileTreeView = it
				it.setDefaultNodeDragListener(this)
			}
		}

	private fun tryRestoreState(
		rootNode: TreeNode,
		state: String? = viewModel.savedState,
	) {
		if (!TextUtils.isEmpty(state) && fileTreeView != null) {
			fileTreeView!!.collapseAll()
			val openNodes =
				state!!
					.split(AndroidTreeView.NODES_PATH_SEPARATOR.toRegex())
					.dropLastWhile { it.isEmpty() }
			restoreNodeState(rootNode, HashSet(openNodes))
		}

		if (rootNode.children.isNotEmpty()) {
			rootNode.childAt(0)?.let { projectRoot -> expandNode(projectRoot, false) }
		}
	}

	private fun restoreNodeState(
		root: TreeNode,
		openNodes: Set<String>,
	) {
		for (node in root.children) {
			if (openNodes.contains(node.path)) {
				listNode(node) {
					expandNode(node, false)
					restoreNodeState(node, openNodes)
				}
			}
		}
	}

	private fun onExternalDropCompleted(
		targetNode: TreeNode?,
		targetFile: File,
		importedCount: Int,
	) {
		refreshNodeAfterDrop(targetNode, targetFile)
		flashSuccess(
			if (importedCount == 1) {
				getString(R.string.msg_file_tree_drop_imported_single)
			} else {
				getString(R.string.msg_file_tree_drop_imported_multiple, importedCount)
			},
		)
	}

	private fun refreshNodeAfterDrop(
		targetNode: TreeNode?,
		targetFile: File,
	) {
		if (targetNode == null) {
			listProjectFiles()
			return
		}

		if (targetFile.isDirectory) {
			setLoading(targetNode)
			listNode(targetNode) { expandNode(targetNode) }
			return
		}

		val parentNode = targetNode.parent
		if (parentNode?.value?.isDirectory == true) {
			setLoading(parentNode)
			listNode(parentNode) { expandNode(parentNode) }
		} else {
			listProjectFiles()
		}
	}

	companion object {
		// Should be same as defined in layout/activity_layouteditor.xml
		const val TAG = "editor.fileTree"

		// Debounce window for coalescing write bursts into one refresh.
		private const val PLUGIN_REFRESH_DEBOUNCE_MS = 250L

		@JvmStatic
		fun newInstance(): FileTreeFragment = FileTreeFragment()
	}
}
