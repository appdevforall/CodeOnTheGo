package org.appdevforall.codeonthego.fragments.debug

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import io.sentry.Sentry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuState
import moe.shizuku.manager.model.ServiceStatus
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.databinding.FragmentDebuggerBinding
import org.appdevforall.codeonthego.debug.isColorOs
import org.appdevforall.codeonthego.fragments.EmptyStateFragment
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag.DEBUG_NOT_CONNECTED
import org.appdevforall.codeonthego.idetooltips.TooltipTag.DEBUG_OUTPUT_CALLSTACK
import org.appdevforall.codeonthego.idetooltips.TooltipTag.DEBUG_OUTPUT_VARIABLES
import org.appdevforall.codeonthego.idetooltips.TooltipTag.DEBUG_THREAD_SELECTOR
import org.appdevforall.codeonthego.lsp.debug.model.ThreadDescriptor
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState
import org.appdevforall.codeonthego.utils.getTextWithIcon
import org.appdevforall.codeonthego.utils.isAtLeastR
import org.appdevforall.codeonthego.utils.viewLifecycleScope
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.appdevforall.codeonthego.viewmodel.WADBConnectionViewModel
import org.slf4j.LoggerFactory

/**
 * @author Akash Yadav
 */
class DebuggerFragment : EmptyStateFragment<FragmentDebuggerBinding>(FragmentDebuggerBinding::inflate) {
	private var tabs: Array<Pair<String, () -> Fragment>>? = null
	private val viewModel by activityViewModels<DebuggerViewModel>()
	private val wadbConnection by activityViewModels<WADBConnectionViewModel>()
	private var mediator: TabLayoutMediator? = null

	companion object {
		private val logger = LoggerFactory.getLogger(DebuggerFragment::class.java)

		// values of the following variables are determined by the order in
		// in which they are defined in fragment_debugger.xml
		const val VIEW_DEBUGGER = 0
		const val VIEW_WADB_PAIRING = 1

		const val TABS_COUNT = 2
		const val TAB_INDEX_VARIABLES = 0
		const val TAB_INDEX_CALL_STACK = 1
	}

	override fun onViewCreated(
		view: View,
		savedInstanceState: Bundle?,
	) {
		super.onViewCreated(view, savedInstanceState)

		tabs =
			Array(TABS_COUNT) { position ->
				when (position) {
					TAB_INDEX_VARIABLES -> getString(R.string.debugger_variables) to { VariableListFragment() }
					TAB_INDEX_CALL_STACK -> getString(R.string.debugger_call_stack) to { CallStackFragment() }
					else -> throw IllegalStateException("Unknown position: $position")
				}
			}

		binding.debuggerContents.threadLayoutSelector.spinnerLayout.setOnLongPressListener {
			showToolTipDialog(
				DEBUG_THREAD_SELECTOR,
				binding.debuggerContents.threadLayoutSelector.root,
			)
		}

		binding.debuggerContents.debuggerContentContainer.rootView.setOnLongClickListener { view ->
			if (viewModel.connectionState.value == DebuggerConnectionState.DETACHED) {
				showToolTipDialog(DEBUG_NOT_CONNECTED, view)
			}
			true
		}

		viewLifecycleScope.launch(Dispatchers.Main) {
			ShizukuState.reload().await()
		}

		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.CREATED) {
				launch {
					ShizukuState.serviceStatus.collectLatest { currentStatus ->
						// update the empty state when the Shizuku connection state changes
						// ensure that we don't try to access view model if the fragment is
						// detached by using lifecycleScope here
						lifecycleScope.launch {
							emptyStateViewModel.setEmpty(shouldShowEmptyState())
						}

						withContext(Dispatchers.IO) {
							onShizukuServiceStatusChange(currentStatus)
						}
					}
				}
				launch {
					// A VM that attaches while the pairing view shows takes the tab back.
					viewModel.connectionState.collectLatest { state ->
						if (state >= DebuggerConnectionState.ATTACHED && viewModel.currentView == VIEW_WADB_PAIRING) {
							viewModel.currentView = VIEW_DEBUGGER
						}
					}
				}
			}
		}

		viewLifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				launch {
					emptyStateViewModel.isEmpty.collectLatest { isEmpty ->
						if (isEmpty) {
							withContext(Dispatchers.Main) {
								binding.debuggerContents.threadLayoutSelector.spinnerText
									.clearListSelection()
							}
						}
					}
				}

				viewModel.observeCurrentView(
					scope = this,
					notifyOn = Dispatchers.Main,
				) { viewIndex ->
					binding.root.displayedChild = viewIndex
					emptyStateViewModel.setEmpty(shouldShowEmptyState(currentView = viewIndex))
				}

				viewModel.observeConnectionState(
					scope = this,
					notifyOn = Dispatchers.Main,
				) { state ->
					emptyStateViewModel.setEmpty(shouldShowEmptyState(debuggerConnectionState = state))
					emptyStateViewModel.setEmptyMessage(getEmptyStateMessage(debuggerConnectionState = state))
				}

				viewModel.observeLatestThreads(
					scope = this,
					notifyOn = Dispatchers.IO,
				) { threads ->
					val descriptors =
						threads
							.map { thread ->
								async { thread.resolve() }
							}.awaitAll()

					withContext(Dispatchers.Main) {
						emptyStateViewModel.setEmpty(shouldShowEmptyState(hasThreadData = threads.isNotEmpty()))
						binding.debuggerContents.threadLayoutSelector.spinnerText.setAdapter(
							ThreadSelectorListAdapter(
								requireContext(),
								descriptors,
								onItemLongClick = { _, _, _ ->
									showToolTipDialog(
										DEBUG_THREAD_SELECTOR,
										binding.debuggerContents.debuggerContentContainer.rootView,
									)
								},
							),
						)
					}
				}

				viewModel.observeLatestSelectedThread(
					scope = this,
					notifyOn = Dispatchers.IO,
				) { thread, index ->
					if (index < 0) {
						return@observeLatestSelectedThread
					}

					val descriptor = thread!!.resolve()
					withContext(Dispatchers.Main) {
						this@DebuggerFragment.context?.also { context ->
							binding.debuggerContents.threadLayoutSelector.spinnerText.apply {
								listSelection = index
								setText(
									descriptor?.displayText()
										?: context.getString(R.string.debugger_thread_resolution_failure),
									false,
								)
							}
						}
					}
				}
			}
		}

		emptyStateViewModel.setEmptyMessage(getEmptyStateMessage())
		binding.debuggerContents.threadLayoutSelector.spinnerText.setOnItemClickListener { _, _, index, _ ->
			viewLifecycleScope.launch {
				viewModel.setSelectedThreadIndex(index)
			}
		}

		mediator =
			TabLayoutMediator(
				binding.debuggerContents.tabs,
				binding.debuggerContents.pager,
			) { tab, position ->
				tab.text = tabs?.get(position)?.first
				tab.view.setOnLongClickListener { view ->
					when (position) {
						0 -> showToolTipDialog(DEBUG_OUTPUT_VARIABLES, view)
						1 -> showToolTipDialog(DEBUG_OUTPUT_CALLSTACK, view)
					}
					true
				}
			}
		tabs?.let { tab ->
			binding.debuggerContents.pager.adapter =
				DebuggerPagerAdapter(
					childFragmentManager,
					viewLifecycleOwner.lifecycle,
					tab.map { it.second },
				)
		}
		mediator?.attach()
	}

	override fun onDestroyView() {
		mediator?.detach()
		mediator = null
		tabs = null

		with(binding.debuggerContents.threadLayoutSelector.spinnerText) {
			onItemClickListener = null
		}

		binding.debuggerContents.pager.adapter = null

		super.onDestroyView()
	}

	override fun onFragmentLongPressed() {
		showToolTipDialog(DEBUG_NOT_CONNECTED)
	}

	private fun shouldShowEmptyState(
		currentView: Int = viewModel.currentView,
		debuggerConnectionState: DebuggerConnectionState = viewModel.connectionState.value,
		hasThreadData: Boolean = viewModel.allThreads.value.isNotEmpty(),
	): Boolean {
		val logMsg = "Showing empty state because: {}"
		if (debuggerConnectionState < DebuggerConnectionState.ATTACHED) {
			// we're not debugging anything
			logger.debug(logMsg, "No VM is attached.")
			return true
		}

		if (!hasThreadData) {
			// we don't have any thread data, even when we're connected to a VM
			// We handle this by showing an alternative error message
			logger.debug(logMsg, "No thread data is available.")
			return true
		}

		val isDebuggerView = currentView == VIEW_DEBUGGER
		if (!isDebuggerView) {
			// we're not supposed to show the debugger view
			logger.debug(logMsg, "Current view is not the debugger view.")
			return true
		}

		// all conditions met, show the debugger view
		return false
	}

	private fun getEmptyStateMessage(
		newMessage: String? = null,
		debuggerConnectionState: DebuggerConnectionState = viewModel.connectionState.value,
	): CharSequence {
		val message =
			when (debuggerConnectionState) {
				// not connected to a VM
				DebuggerConnectionState.DETACHED -> {
					detachedMessage()
				}

				// connected, but not suspended
				DebuggerConnectionState.ATTACHED -> {
					viewModel.debugClient.clientOrNull?.let { client ->
						val connectedMessage =
							getString(
								R.string.debugger_state_connected,
								client.name,
								client.version,
							)
						connectedMessage
					}
				}

				// ----
				// No need to show any message for below states
				// the debugger UI will show the active threads, variables and call stack when the
				// VM is in one of these states

				// suspended, but not due to a breakpoint hit or step event
				DebuggerConnectionState.SUSPENDED -> {
					null
				}

				// suspended due to a breakpoint hit or step event
				DebuggerConnectionState.AWAITING_BREAKPOINT -> {
					null
				}
			}

		if (message != null) {
			return message
		}

		if (newMessage != null) {
			return newMessage
		}

		return detachedMessage()
	}

	private fun detachedMessage(): CharSequence {
		val message = requireContext().getTextWithIcon(R.string.debugger_state_detached, R.drawable.ic_db_startdebugger)
		if (!isColorOs(Build.MANUFACTURER)) return message
		return TextUtils.concat(message, "\n\n", getString(R.string.debug_app_coloros))
	}

	fun showToolTipDialog(
		tag: String,
		anchorView: View? = null,
	) {
		anchorView?.let {
			TooltipManager.showIdeCategoryTooltip(requireContext(), it, tag)
		}
	}

	private fun onShizukuServiceStatusChange(status: ServiceStatus?) {
		logger.debug("Shizuku service status changed: {}", status)
		var newView = VIEW_DEBUGGER

		// Debugging no longer needs Shizuku: never hide an attached session behind the profiler's pairing.
		if (isAtLeastR() &&
			viewModel.connectionState.value < DebuggerConnectionState.ATTACHED &&
			status?.isRunning != true &&
			wadbConnection.status.value is WADBConnectionViewModel.ConnectionStatus.Connecting
		) {
			// show the pairing screen only when Shizuku is in the connecting state
			// and not already connected
			newView = VIEW_WADB_PAIRING
		}

		viewModel.currentView = newView
		// An attach since the check above found the debugger's view, and changed nothing.
		if (newView != VIEW_DEBUGGER && viewModel.connectionState.value >= DebuggerConnectionState.ATTACHED) {
			viewModel.currentView = VIEW_DEBUGGER
		}
		emptyStateViewModel.setEmptyMessage(getEmptyStateMessage())
	}
}

class DebuggerPagerAdapter(
	fragmentManager: FragmentManager,
	lifecycle: Lifecycle,
	private val factories: List<() -> Fragment>,
) : FragmentStateAdapter(fragmentManager, lifecycle) {
	override fun getItemCount(): Int = factories.size

	override fun createFragment(position: Int): Fragment = factories[position].invoke()
}

class ThreadSelectorListAdapter(
	context: Context,
	items: List<ThreadDescriptor?>,
	private val onItemLongClick: ((ThreadDescriptor, Int, View) -> Unit),
) : ArrayAdapter<ThreadDescriptor?>(context, android.R.layout.simple_dropdown_item_1line, items) {
	@SuppressLint("ClickableViewAccessibility")
	override fun getView(
		position: Int,
		convertView: View?,
		parent: ViewGroup,
	): View {
		val inflater = LayoutInflater.from(this.context)
		val view =
			(
				convertView ?: inflater.inflate(
					android.R.layout.simple_dropdown_item_1line,
					parent,
					false,
				)
			) as TextView

		val item = getItem(position)
		if (item == null) {
			view.text = context.getString(R.string.debugger_thread_resolution_failure)
			return view
		}

		val isEnabled = item.state != ThreadState.UNKNOWN && item.state != ThreadState.ZOMBIE

		if (isEnabled) {
			var longPressDetected = false

			val gestureDetector =
				GestureDetector(
					context,
					object : GestureDetector.SimpleOnGestureListener() {
						override fun onLongPress(e: MotionEvent) {
							longPressDetected = true
							try {
								view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
								if (view.isAttachedToWindow) {
									onItemLongClick.invoke(item, position, view)
								}
							} catch (e: Exception) {
								Sentry.captureException(e)
							}
						}

						override fun onDown(e: MotionEvent): Boolean {
							longPressDetected = false
							return true
						}
					},
				)

			view.setOnTouchListener { _, event ->
				gestureDetector.onTouchEvent(event)
				longPressDetected
			}
		} else {
			view.setOnTouchListener(null)
		}

		view.isEnabled = isEnabled
		view.text = item.displayText()
		view.alpha = if (isEnabled) 1f else 0.5f
		return view
	}
}
