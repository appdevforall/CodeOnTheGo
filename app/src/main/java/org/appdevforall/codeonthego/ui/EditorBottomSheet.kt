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

package org.appdevforall.codeonthego.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewTreeObserver
import android.widget.RelativeLayout
import androidx.activity.viewModels
import androidx.annotation.GravityInt
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.transition.TransitionManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.tabs.TabLayout.OnTabSelectedListener
import com.google.android.material.tabs.TabLayout.Tab
import com.google.android.material.tabs.TabLayoutMediator
import com.google.android.material.transition.MaterialSharedAxis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.adapters.DiagnosticsAdapter
import org.appdevforall.codeonthego.adapters.EditorBottomSheetTabAdapter
import org.appdevforall.codeonthego.adapters.SearchListAdapter
import org.appdevforall.codeonthego.databinding.LayoutEditorBottomSheetBinding
import org.appdevforall.codeonthego.fragments.EmptyStateFragment
import org.appdevforall.codeonthego.fragments.output.SearchableOutputFragment
import org.appdevforall.codeonthego.fragments.output.ShareableOutputFragment
import org.appdevforall.codeonthego.fragments.output.ViewOptionsOutputFragment
import org.appdevforall.codeonthego.fragments.output.WrappableOutputFragment
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.IDELanguageClientImpl
import org.appdevforall.codeonthego.models.LogLine
import org.appdevforall.codeonthego.preferences.internal.EditorPreferences
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.tasks.runOnUiThread
import org.appdevforall.codeonthego.utils.DiagnosticsFormatter
import org.appdevforall.codeonthego.utils.IntentUtils.shareFile
import org.appdevforall.codeonthego.utils.Symbols.forFile
import org.appdevforall.codeonthego.utils.clearLongPressHelp
import org.appdevforall.codeonthego.utils.displayTooltipOnLongPress
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.utils.isSoftInputVisible
import org.appdevforall.codeonthego.viewmodel.ApkInstallationViewModel
import org.appdevforall.codeonthego.viewmodel.BottomSheetViewModel
import org.appdevforall.codeonthego.viewmodel.BuildOutputViewModel
import org.appdevforall.codeonthego.viewmodel.GitBottomSheetViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlin.math.roundToInt

/**
 * Bottom sheet shown in editor activity.
 * @author Akash Yadav
 */
class EditorBottomSheet
	@JvmOverloads
	constructor(
		context: Context,
		attrs: AttributeSet? = null,
		defStyleAttr: Int = 0,
		defStyleRes: Int = 0,
	) : RelativeLayout(context, attrs, defStyleAttr, defStyleRes) {
		/**
		 * The floor for the collapsed header, and its height whenever the status block fits in it.
		 */
		private val minCollapsedHeight: Float by lazy {
			val localContext = getContext() ?: return@lazy 0f
			localContext.resources.getDimension(R.dimen.editor_sheet_collapsed_height)
		}

		/** What the build-status block last measured at, or 0 before it has been measured. */
		private var measuredStatusHeight = 0f

		/**
		 * While true the collapsed header only grows. A Gradle build narrates one status line
		 * per task, and at a 2x font scale those alternate between one and three rows, so a
		 * header that followed each measurement made the peek jump on every task; it settles
		 * back to fit once the build ends.
		 */
		private var statusHeightRatchet = false
		private val statusTap by lazy { StatusLineTapBinding(binding.buildStatus.statusText) }

		/**
		 * The part of the sheet above the header: its status-bar top padding and the divider row.
		 *
		 * The collapsed peek is the header height alone, so while the sheet is collapsed this much
		 * of the header hangs below the window. The header carries it as bottom padding, so the
		 * status block is laid out in the part that is on screen, and [collapsedHeight] adds it
		 * back when the block needs more room than the floor leaves visible. Zero before the sheet
		 * has been laid out. The inflated root sits inside this view's padding, so its own top is
		 * the padding; the header's top is relative to that root.
		 */
		private val chromeAboveHeader: Int
			get() = binding.root.top + binding.headerContainer.top

		/**
		 * The collapsed header's height.
		 *
		 * A fixed dp cannot hold text. At a 2x font scale the longest Quick Build status lines
		 * wrap to three lines and the swipe hint sits below them, and both were clipped against a
		 * 100dp box - the remedy the line names being the half that went missing. The dimen is
		 * kept as a floor so ordinary text keeps the familiar height; larger text raises it.
		 *
		 * The height goes onto the header's ViewFlipper, so it counts the status block only while
		 * that is the child on show: the symbol input and the install-progress row wrap their own
		 * content and keep the floor, whatever the status line last measured at.
		 */
		private val collapsedHeight: Float
			get() =
				collapsedHeaderHeightPx(
					minCollapsedHeight,
					measuredStatusHeight,
					chromeAboveHeader,
					statusShown = binding.headerContainer.displayedChild == CHILD_HEADER,
				)
		private val behavior: BottomSheetBehavior<EditorBottomSheet> by lazy {
			BottomSheetBehavior.from(this).apply {
				isFitToContents = false
				skipCollapsed = true
			}
		}

		@JvmField
		var binding: LayoutEditorBottomSheetBinding
		val pagerAdapter: EditorBottomSheetTabAdapter

		private var anchorOffset = 0
		private var isImeVisible = false
		private var isSearchModeActive = false
		private var windowInsets: Insets? = null
		private var lastNotifiedVisiblePeekHeight = -1

		/** Visible height of the collapsed sheet above the bottom edge, excluding transparent top padding. */
		val visibleCollapsedHeight: Int
			get() = visibleCollapsedHeightPx(behavior.peekHeight, paddingTop)

		/** How many pixels of [view], which is drawn at [scale], are behind the sheet while it is open. */
		fun heightInFrontOf(
			view: View,
			scale: Float,
		): Int {
			val isClosed = behavior.state == BottomSheetBehavior.STATE_COLLAPSED || behavior.state == BottomSheetBehavior.STATE_HIDDEN
			// A floating tab is in another window.
			if (isClosed || view.rootView !== rootView) return 0

			return heightBehindSheetPx(
				viewTop = view.topInWindow(),
				viewHeight = view.height,
				scale = scale,
				sheetTop = binding.root.topInWindow(),
			)
		}

		private fun View.topInWindow(): Int = IntArray(2).also(::getLocationInWindow)[1]

		/** Invoked when [visibleCollapsedHeight] changes due to peek height, font scale, search mode, or top inset updates. */
		var onVisiblePeekHeightChanged: ((Int) -> Unit)? = null
			set(value) {
				field = value
				lastNotifiedVisiblePeekHeight = -1
			}

		private val insetBottom: Int
			get() = if (isImeVisible) 0 else windowInsets?.bottom ?: 0

		private val viewModel by (context as FragmentActivity).viewModels<BottomSheetViewModel>()
		private val apkViewModel by (context as FragmentActivity).viewModels<ApkInstallationViewModel>()
		private val buildOutputViewModel by (context as FragmentActivity).viewModels<BuildOutputViewModel>()
		private val gitViewModel by (context as FragmentActivity).viewModel<GitBottomSheetViewModel>()
		private lateinit var mediator: TabLayoutMediator
		private var shareJob: Job? = null
		private var fragmentEmptyStateJob: Job? = null
		private var currentObservedFragment: Fragment? = null

		// BottomSheetBehavior repositions the sheet after layout without triggering onSlide,
		// so refresh the FABs afterward. The peek and the header's padding go with them: the
		// chrome above the header is only known once the sheet has been laid out, and its
		// status-bar padding can land after the header was first padded.
		private val fabLayoutChangeListener =
			OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
				post {
					updateFabVisibility(viewModel.sheetState.value)
					applyPeekHeight()
					applyCollapsedHeaderChrome()
				}
			}

		companion object {
			private val log = LoggerFactory.getLogger(EditorBottomSheet::class.java)

			const val CHILD_HEADER = 0
			const val CHILD_SYMBOL_INPUT = 1
			const val CHILD_ACTION = 2
		}

		init {
			require(context is FragmentActivity)

			val inflater = LayoutInflater.from(context)
			binding = LayoutEditorBottomSheetBinding.inflate(inflater)
			pagerAdapter = EditorBottomSheetTabAdapter(context)
			binding.pager.adapter = pagerAdapter

			removeAllViews()
			addView(binding.root)

			initialize(context)

			context.lifecycleScope.launch {
				context.repeatOnLifecycle(Lifecycle.State.STARTED) {
					launch {
						apkViewModel.sessionState.collectLatest { state ->
							onApkInstallationSessionChanged(state)
						}
					}
					launch {
						var previousSheetState = BottomSheetBehavior.STATE_COLLAPSED
						viewModel.sheetState.collectLatest { state ->
							val isNowExpanded =
								state.sheetState == BottomSheetBehavior.STATE_EXPANDED ||
									state.sheetState == BottomSheetBehavior.STATE_HALF_EXPANDED
							val wasExpanded =
								previousSheetState == BottomSheetBehavior.STATE_EXPANDED ||
									previousSheetState == BottomSheetBehavior.STATE_HALF_EXPANDED

							if (isNowExpanded && !wasExpanded && pagerAdapter.isGitTab(state.currentTab)) {
								gitViewModel.refreshStatus()
							}
							previousSheetState = state.sheetState
							updateFabVisibility(state)
						}
					}
				}
			}
		}

		private fun initialize(context: FragmentActivity) {
			mediator =
				TabLayoutMediator(binding.tabs, binding.pager, true, true) { tab, position ->
					tab.text = pagerAdapter.getTitle(position)
					tab.view.setOnLongClickListener { view ->
						val tooltipTag =
							pagerAdapter.getTooltipTag(position) ?: return@setOnLongClickListener true
						TooltipManager.showTooltip(
							context = context,
							anchorView = view,
							category = pagerAdapter.getTooltipCategory(position),
							tag = tooltipTag,
						)
						true
					}
				}

			mediator.attach()
			binding.pager.isUserInputEnabled = false

			binding.tabs.addOnTabSelectedListener(
				object : OnTabSelectedListener {
					override fun onTabSelected(tab: Tab) {
						// update view model in case the tab was selected
						// by user input; the sheetState collector refreshes the FABs.
						viewModel.setSheetState(currentTab = tab.position)
						updateWordWrapButtonState(EditorPreferences.outputWordWrap)
					}

					override fun onTabUnselected(tab: Tab) {}

					override fun onTabReselected(tab: Tab) {
						if (pagerAdapter.isGitTab(tab.position)) {
							gitViewModel.refreshStatus(force = true)
						}
					}
				},
			)

			binding.shareOutputAction.setOnClickListener {
				val fragment = pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
				if (fragment !is ShareableOutputFragment) {
					log.error("Unknown fragment: {}", fragment)
					return@setOnClickListener
				}
				if (shareJob?.isActive == true) return@setOnClickListener

				binding.shareOutputAction.isEnabled = false
				binding.clearOutputAction.isEnabled = false

				shareJob =
					context.lifecycleScope.launch {
						try {
							val (filename, content) =
								withContext(Dispatchers.IO) {
									fragment.getShareableFilename() to fragment.getShareableContent()
								}

							if (!isAttachedToWindow) return@launch
							shareText(text = content, type = filename)
						} catch (t: Throwable) {
							if (isAttachedToWindow) {
								Log.w("EditorBottomSheet", "Share failed", t)
								flashError(context.getString(R.string.unknown_error))
							}
						} finally {
							if (isAttachedToWindow) {
								// The share job is still active while its own finally runs, so it must be
								// cleared first or updateActionButtonsEnabledState would keep the share and
								// clear actions disabled. Also re-read the current tab: it may have changed
								// since the share started.
								shareJob = null
								val current = pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
								val isCurrentEmpty = (current as? EmptyStateFragment<*>)?.isSourceEmpty == true
								updateActionButtonsEnabledState(isSourceEmpty = isCurrentEmpty)
							}
						}
					}
			}
			binding.shareOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_SHARE_EXTERNAL)

			binding.clearOutputAction.setOnClickListener {
				val fragment =
					pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
				if (fragment !is ShareableOutputFragment) {
					log.error("Unknown fragment: {}", fragment)
					return@setOnClickListener
				}
				(fragment as ShareableOutputFragment).clearOutput()
			}
			binding.clearOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_CLEAR)

			binding.copyDiagnosticsFab.setOnClickListener {
				copyDiagnosticsToClipboard()
			}

			binding.searchOutputAction.setOnClickListener {
				val fragment = pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
				if (fragment !is SearchableOutputFragment) {
					log.error("Unknown fragment: {}", fragment)
					return@setOnClickListener
				}
				// Search happens inside the sheet, so it must be expanded to be usable
				viewModel.setSheetState(sheetState = BottomSheetBehavior.STATE_EXPANDED)
				fragment.beginSearch()
			}
			binding.searchOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_SEARCH)

			binding.filterOutputAction.setOnClickListener {
				val fragment = pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
				if (fragment !is SearchableOutputFragment) {
					log.error("Unknown fragment: {}", fragment)
					return@setOnClickListener
				}
				viewModel.setSheetState(sheetState = BottomSheetBehavior.STATE_EXPANDED)
				fragment.toggleFilterBar()
			}
			binding.filterOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_FILTER)

			updateWordWrapButtonState(EditorPreferences.outputWordWrap)
			binding.wordWrapOutputAction.setOnClickListener {
				val newState = !EditorPreferences.outputWordWrap
				EditorPreferences.outputWordWrap = newState
				updateWordWrapButtonState(newState)
			}
			binding.wordWrapOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_WORD_WRAP)

			binding.viewOptionsOutputAction.setOnClickListener {
				val fragment = pagerAdapter.getFragmentAtIndex<Fragment>(binding.tabs.selectedTabPosition)
				if (fragment is ViewOptionsOutputFragment) {
					fragment.showViewOptions(it)
				}
			}
			binding.viewOptionsOutputAction.displayTooltipOnLongPress(context, TooltipTag.OUTPUT_VIEW_OPTIONS)

			binding.headerContainer.setOnClickListener {
				viewModel.setSheetState(sheetState = BottomSheetBehavior.STATE_EXPANDED)
			}

			ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
				val insetBottomBefore = insetBottom
				this.windowInsets =
					insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
				// Before API 29 these insets include the keyboard, and the activity hears the keyboard
				// close before this view does: showChild has already sized the header with the
				// keyboard's height in insetBottom, which pushed the status line below the screen.
				if (insetBottom != insetBottomBefore) {
					applyCollapsedHeaderHeight()
					applyCollapsedHeaderChrome()
				}
				insets
			}

			addOnLayoutChangeListener(fabLayoutChangeListener)
		}

		override fun onDetachedFromWindow() {
			shareJob?.cancel()
			shareJob = null
			currentObservedFragment = null
			fragmentEmptyStateJob?.cancel()
			fragmentEmptyStateJob = null
			if (this::mediator.isInitialized) {
				mediator.detach()
			}

			binding.tabs.clearOnTabSelectedListeners()
			binding.shareOutputAction.setOnClickListener(null)
			binding.shareOutputAction.clearLongPressHelp()
			binding.clearOutputAction.setOnClickListener(null)
			binding.clearOutputAction.clearLongPressHelp()
			binding.searchOutputAction.setOnClickListener(null)
			binding.searchOutputAction.clearLongPressHelp()
			binding.filterOutputAction.setOnClickListener(null)
			binding.filterOutputAction.clearLongPressHelp()
			binding.wordWrapOutputAction.setOnClickListener(null)
			binding.wordWrapOutputAction.clearLongPressHelp()
			binding.viewOptionsOutputAction.setOnClickListener(null)
			binding.viewOptionsOutputAction.clearLongPressHelp()
			binding.copyDiagnosticsFab.setOnClickListener(null)
			binding.headerContainer.setOnClickListener(null)
			setStatusTap(null, null)
			removeOnLayoutChangeListener(fabLayoutChangeListener)
			ViewCompat.setOnApplyWindowInsetsListener(this, null)

			binding.pager.adapter = null

			pagerAdapter.clearAll()
			super.onDetachedFromWindow()
		}

		private fun updateWordWrapButtonState(isWordWrapEnabled: Boolean) {
			binding.wordWrapOutputAction.isChecked = isWordWrapEnabled
			binding.wordWrapOutputAction.contentDescription =
				context.getString(
					if (isWordWrapEnabled) R.string.cd_disable_word_wrap else R.string.cd_enable_word_wrap,
				)
		}

		private fun onApkInstallationSessionChanged(state: ApkInstallationViewModel.SessionState) {
			when (state) {
				ApkInstallationViewModel.SessionState.Idle -> {
					setActionProgress(0)
					showChild(CHILD_HEADER)
				}

				is ApkInstallationViewModel.SessionState.InProgress -> {
					setActionText(context.getString(R.string.msg_installing_apk))
					setActionProgress(state.progress)
					showChild(CHILD_ACTION)
				}

				is ApkInstallationViewModel.SessionState.Finished -> {
					setActionProgress(0)
					showChild(CHILD_HEADER)
					if (!state.isSuccess) {
						flashError(context.getString(R.string.title_installation_failed))
					}

					apkViewModel.resetState()
				}
			}
		}

		fun setCurrentTab(
			@BottomSheetViewModel.TabDef tabIndex: Int,
		) {
			if (binding.tabs.selectedTabPosition == tabIndex) {
				return
			}

			if (tabIndex < 0 || tabIndex > binding.tabs.tabCount) {
				return
			}

			binding.tabs.getTabAt(tabIndex)?.select()
		}

		/**
		 * Set whether the input method is visible.
		 */
		fun setImeVisible(isVisible: Boolean) {
			isImeVisible = isVisible
			behavior.isGestureInsetBottomIgnored = true
			applyPeekHeight()
		}

		fun setSearchModeActive(isActive: Boolean) {
			isSearchModeActive = isActive
			if (isActive && behavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
				behavior.state = BottomSheetBehavior.STATE_COLLAPSED
			}
			applyPeekHeight()
		}

		private fun applyPeekHeight() {
			behavior.peekHeight = if (isSearchModeActive) 0 else collapsedHeight.roundToInt()
			notifyVisiblePeekHeightChanged()
		}

		fun notifyVisiblePeekHeightChanged() {
			val listener = onVisiblePeekHeightChanged ?: return
			val visibleHeight = visibleCollapsedHeight
			if (visibleHeight == lastNotifiedVisiblePeekHeight) {
				return
			}
			lastNotifiedVisiblePeekHeight = visibleHeight
			listener(visibleHeight)
		}

		/**
		 * Pads the collapsed header so its content box ends at the window, not [chromeAboveHeader]
		 * px below it. Only while collapsed: mid-slide the padding belongs to [onSlide].
		 */
		private fun applyCollapsedHeaderChrome() {
			if (behavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
				return
			}
			binding.headerContainer.updatePaddingRelative(bottom = insetBottom + chromeAboveHeader)
		}

		/**
		 * Re-measures the build-status block and, if it now needs more room than the header has,
		 * grows the header to fit it.
		 *
		 * The header's height is set explicitly (a slide scales it), so the block cannot simply
		 * wrap - it has to be measured against an unbounded height on its own. Only applied while
		 * the sheet is collapsed: mid-slide the height belongs to [onSlide], which reads
		 * [collapsedHeight] itself and so picks the new value up on its next frame.
		 */
		private fun refreshCollapsedHeight() {
			val header = binding.headerContainer
			val status = binding.buildStatus.root
			if (header.width == 0) {
				return
			}
			// AT_MOST, not UNSPECIFIED: ConstraintLayout does not support an UNSPECIFIED height
			// spec. It reports a height that leaves the swipe hint out, and that stale figure is
			// what the block is then laid out at, clipping the hint away.
			status.measure(
				MeasureSpec.makeMeasureSpec(header.width, MeasureSpec.EXACTLY),
				MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels, MeasureSpec.AT_MOST),
			)
			val measured =
				statusHeightAfterMeasure(measuredStatusHeight, status.measuredHeight.toFloat(), statusHeightRatchet)
			// Only a changed height needs a layout pass. setStatus's own setText already scheduled
			// one for the text, and this runs on every Gradle task line, so an unconditional
			// request here would add a second measure/layout round-trip per progress event.
			if (measured <= 0f || measured == measuredStatusHeight) {
				return
			}
			measuredStatusHeight = measured
			// The measure above ran outside a layout pass, so ask for a real one to replace it.
			header.requestLayout()
			applyCollapsedHeaderHeight()
		}

		/**
		 * Puts the current [collapsedHeight] onto the header and the peek. Only while collapsed:
		 * mid-slide the height belongs to [onSlide], which reads [collapsedHeight] every frame.
		 */
		private fun applyCollapsedHeaderHeight() {
			if (behavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
				return
			}
			applyPeekHeight()
			binding.headerContainer.updateLayoutParams<LayoutParams> {
				height = (collapsedHeight + insetBottom).roundToInt()
			}
		}

		fun setOffsetAnchor(view: View) {
			val listener =
				object : ViewTreeObserver.OnGlobalLayoutListener {
					override fun onGlobalLayout() {
						view.viewTreeObserver.removeOnGlobalLayoutListener(this)
						anchorOffset = view.height + view.context.dpToPx(1f)

						applyPeekHeight()
						behavior.expandedOffset = anchorOffset
						behavior.isGestureInsetBottomIgnored = true

						binding.root.updatePadding(bottom = anchorOffset + insetBottom)
						binding.headerContainer.apply {
							updatePaddingRelative(bottom = insetBottom + chromeAboveHeader)
							updateLayoutParams<LayoutParams> {
								height = (collapsedHeight + insetBottom).roundToInt()
							}
						}
					}
				}

			view.viewTreeObserver.addOnGlobalLayoutListener(listener)
		}

		fun resetOffsetAnchor() {
			anchorOffset = 0
			applyPeekHeight()
			behavior.expandedOffset = 0
			binding.root.updatePadding(bottom = insetBottom)
			binding.headerContainer.apply {
				updatePaddingRelative(bottom = insetBottom + chromeAboveHeader)
				updateLayoutParams<LayoutParams> {
					height = (collapsedHeight + insetBottom).roundToInt()
				}
			}
		}

		/** Shrinks and fades the header as the sheet rises, to nothing at the half-expanded position. */
		fun onSlide() {
			val parentHeight = (parent as View).height
			val collapse =
				headerCollapseFraction(
					sheetTop = top,
					collapsedTop = parentHeight - behavior.peekHeight,
					halfExpandedTop = (parentHeight * (1 - behavior.halfExpandedRatio)).toInt(),
				)
			val heightScale = 1f - collapse

			val paddingScale =
				if (!isImeVisible) {
					heightScale
				} else {
					0f
				}

			val padding = insetBottom * paddingScale
			binding.headerContainer.apply {
				updateLayoutParams<LayoutParams> {
					height = ((collapsedHeight + padding) * heightScale).roundToInt()
				}
				alpha = (1f - 2f * collapse).coerceAtLeast(0f)
				// The chrome padding goes with the header: as the sheet rises the header shrinks to
				// nothing, and none of it hangs below the window any more.
				updatePaddingRelative(
					bottom = (padding + chromeAboveHeader * heightScale).roundToInt(),
				)
			}

			updateFabTranslation()
		}

		fun showChild(index: Int) {
			binding.headerContainer.displayedChild = index
			// collapsedHeight depends on which child is on show, so the header is re-sized with
			// it: the status block's extra rows must not come along to the symbol input or the
			// install-progress row, and must be back when the status returns.
			applyCollapsedHeaderHeight()
		}

		fun setActionText(text: CharSequence) {
			binding.bottomAction.actionText.text = text
		}

		fun setActionProgress(progress: Int) {
			binding.bottomAction.progress.setProgressCompat(progress, true)
		}

		fun appendApkLog(line: LogLine) {
			pagerAdapter.logFragment?.appendLog(line)
		}

		/**
		 * Records a line of build output and shows it if the Build Output tab is on screen.
		 *
		 * The view model is written first and unconditionally: the pager destroys
		 * [org.appdevforall.codeonthego.fragments.output.BuildOutputFragment] whenever another tab is
		 * shown, so while the fragment was the only writer, a build started from the AI agent's tab
		 * -- the one place the user necessarily is when the agent builds -- left no log behind.
		 */
		fun appendBuildOut(str: String?) {
			if (str == null || shouldFilter(str)) return
			buildOutputViewModel.appendAsync(str)
			pagerAdapter.buildOutputFragment?.appendOutput(str)
		}

		private val suppressedGradleWarnings =
			listOf(
				// Matched with contains(), so the build-tools version is deliberately left
				// out: the path moves with Environment.BUILD_TOOLS_VERSION and a hardcoded
				// version silently stops matching, resurfacing the warning to users.
				"The option setting 'android.aapt2FromMavenOverride=",
				"The org.gradle.api.plugins.BasePluginConvention type has been deprecated.",
				"The org.gradle.api.plugins.Convention type has been deprecated.",
				"The BasePluginExtension.archivesBaseName property has been deprecated.",
				"The Provider.forUseAtConfigurationTime method has been deprecated.",
				"The BuildIdentifier.getName() method has been deprecated.",
				"Deprecated Gradle features were used in this build",
				"The StartParameter.isConfigurationCacheRequested property has been deprecated.",
				"Retrieving attribute with a null key. This behavior has been deprecated.",
			)

		private fun shouldFilter(msg: String): Boolean = suppressedGradleWarnings.any { msg.contains(it) }

		/**
		 * Starts a new build output session. Clears the view model whether or not the tab exists --
		 * otherwise a build run from another tab appends to the previous build's log, and the agent
		 * reads an error the current build never produced.
		 */
		fun clearBuildOutput() {
			buildOutputViewModel.clear()
			pagerAdapter.buildOutputFragment?.takeIf { it.isAdded }?.clearOutput()
		}

		fun handleDiagnosticsResultVisibility(errorVisible: Boolean) {
			runOnUiThread {
				val fragment = pagerAdapter.diagnosticsFragment
				if (fragment == null || !fragment.isAdded || fragment.isDetached) {
					return@runOnUiThread
				}

				fragment.isEmpty = errorVisible
			}
		}

		fun handleSearchResultVisibility(errorVisible: Boolean) {
			runOnUiThread {
				val fragment = pagerAdapter.searchResultFragment
				if (fragment == null || !fragment.isAdded || fragment.isDetached) {
					return@runOnUiThread
				}
				fragment.isEmpty = errorVisible
			}
		}

		fun setDiagnosticsAdapter(adapter: DiagnosticsAdapter) {
			runOnUiThread { pagerAdapter.diagnosticsFragment?.setAdapter(adapter) }
		}

		fun setSearchResultAdapter(adapter: SearchListAdapter) {
			runOnUiThread { pagerAdapter.searchResultFragment?.setAdapter(adapter) }
		}

		fun refreshSymbolInput(editor: CodeEditorView) {
			binding.symbolInput.refresh(editor.editor, forFile(editor.file))
		}

		fun onSoftInputChanged() {
			if (context !is Activity) {
				log.error("Bottom sheet is not attached to an activity!")
				return
			}

			binding.symbolInput.itemAnimator?.endAnimations()

			TransitionManager.beginDelayedTransition(
				binding.root,
				MaterialSharedAxis(MaterialSharedAxis.Y, false),
			)

			val activity = context as Activity
			showChild(if (activity.isSoftInputVisible()) CHILD_SYMBOL_INPUT else CHILD_HEADER)
		}

		fun setStatus(
			text: CharSequence,
			@GravityInt gravity: Int,
		) {
			runOnUiThread {
				binding.buildStatus.let {
					it.statusText.gravity = gravity
					it.statusText.text = text
				}
				// A tap belongs to the text it was bound for; other text, from any writer, is plain.
				statusTap.onTextWritten(text)
				// A longer line can take more rows than the last one did, so the header has to be
				// re-measured against the new text rather than against the dimen.
				post { refreshCollapsedHeight() }
			}
		}

		/**
		 * Makes the status line a button for a line that asks for a tap, or plain text again with a
		 * null [onTap]. Main thread only, like the status writes it follows; see [bindStatusLineTap].
		 *
		 * @param actionLabel what the tap does, for TalkBack's "double-tap to" announcement.
		 * @param onTap what the tap does, or null for plain text.
		 */
		fun setStatusTap(
			actionLabel: CharSequence?,
			onTap: (() -> Unit)?,
		) {
			statusTap.bind(actionLabel, onTap)
		}

		/**
		 * Whether a user build is narrating into the status line. While it is, the collapsed
		 * header keeps the tallest height it has needed; when it stops, the header re-fits the
		 * final status line.
		 */
		fun setBuildNarrating(narrating: Boolean) {
			if (statusHeightRatchet == narrating) {
				return
			}
			statusHeightRatchet = narrating
			if (!narrating) {
				post { refreshCollapsedHeight() }
			}
		}

		private fun shareFile(file: File) {
			shareFile(context, file, "text/plain")
		}

		private suspend fun shareText(
			text: String?,
			type: String,
		) {
			val content =
				text?.takeIf { it.isNotBlank() } ?: run {
					flashError(context.getString(string.msg_output_text_extraction_failed))
					return
				}

			try {
				val file =
					withContext(Dispatchers.IO) {
						writeTempFile(content, type)
					}
				shareFile(file)
			} catch (e: IOException) {
				Log.w("EditorBottomSheet", "Failed to write temp file for sharing", e)
				flashError(context.getString(string.msg_output_text_extraction_failed))
			}
		}

		private fun writeTempFile(
			text: String,
			type: String,
		): File {
			// use a common name to avoid multiple files
			val path: Path = context.filesDir.toPath().resolve("$type.txt")
			if (Files.exists(path)) {
				Files.delete(path)
			}
			Files.write(path, text.toByteArray(StandardCharsets.UTF_8), CREATE_NEW, WRITE)

			return path.toFile()
		}

		private fun copyDiagnosticsToClipboard() {
			if (!IDELanguageClientImpl.isInitialized()) {
				flashError(context.getString(string.msg_no_diagnostics_to_copy))
				return
			}

			val diagnostics = IDELanguageClientImpl.getInstance().allDiagnostics
			if (diagnostics.isEmpty()) {
				flashError(context.getString(string.msg_no_diagnostics_to_copy))
				return
			}

			val formatted = DiagnosticsFormatter.format(diagnostics)
			val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
			if (clipboard == null) {
				flashError(context.getString(string.msg_clipboard_copy_failed))
				return
			}

			runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("diagnostics", formatted)) }
				.onSuccess { flashSuccess(context.getString(string.msg_diagnostics_copied)) }
				.onFailure { flashError(context.getString(string.msg_clipboard_copy_failed)) }
		}

		private fun updateFabVisibility(state: BottomSheetViewModel.SheetState) {
			when (state.sheetState) {
				BottomSheetBehavior.STATE_DRAGGING, BottomSheetBehavior.STATE_SETTLING -> return
			}

			updateFabTranslation()
			val currentFragment = pagerAdapter.getFragmentAtIndex<Fragment>(state.currentTab)

			val isExpanded =
				state.sheetState == BottomSheetBehavior.STATE_EXPANDED ||
					state.sheetState == BottomSheetBehavior.STATE_HALF_EXPANDED

			val showShareAndClear = isExpanded && currentFragment is ShareableOutputFragment
			val showSearchAndFilter = isExpanded && currentFragment is SearchableOutputFragment
			val showWordWrap = isExpanded && currentFragment is WrappableOutputFragment
			val showViewOptions = isExpanded && currentFragment is ViewOptionsOutputFragment
			val showCopy =
				isExpanded &&
					currentFragment != null &&
					currentFragment === pagerAdapter.diagnosticsFragment

			binding.clearOutputAction.isVisible = showShareAndClear
			binding.shareOutputAction.isVisible = showShareAndClear
			binding.searchOutputAction.isVisible = showSearchAndFilter
			binding.filterOutputAction.isVisible = showSearchAndFilter
			binding.wordWrapOutputAction.isVisible = showWordWrap
			binding.viewOptionsOutputAction.isVisible = showViewOptions
			binding.outputActions.isVisible = showShareAndClear || showSearchAndFilter || showWordWrap || showViewOptions
			binding.copyDiagnosticsFab.isVisible = showCopy

			if (showWordWrap) {
				val isEnabled = EditorPreferences.outputWordWrap
				if (currentFragment.isWordWrapEnabled() != isEnabled) {
					currentFragment.setWordWrapEnabled(isEnabled)
				}
				updateWordWrapButtonState(isEnabled)
			}

			observeCurrentFragmentEmptyState(currentFragment)
		}

		private fun observeCurrentFragmentEmptyState(fragment: Fragment?) {
			if (fragment === currentObservedFragment && fragmentEmptyStateJob?.isActive == true) {
				return
			}

			fragmentEmptyStateJob?.cancel()
			fragmentEmptyStateJob = null
			currentObservedFragment = fragment

			if (fragment !is EmptyStateFragment<*> || !fragment.isAdded || fragment.isDetached || fragment.host == null) {
				updateActionButtonsEnabledState(isSourceEmpty = false)
				return
			}

			val flow =
				fragment.isSourceEmptyFlow ?: run {
					updateActionButtonsEnabledState(isSourceEmpty = false)
					return
				}

			val activity = context as FragmentActivity
			fragmentEmptyStateJob =
				activity.lifecycleScope.launch {
					activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
						flow.collectLatest { isSourceEmpty ->
							if (fragment.isAdded && !fragment.isDetached) {
								updateActionButtonsEnabledState(isSourceEmpty = isSourceEmpty)
							}
						}
					}
				}
		}

		// Gates on source content, not the fragment's isEmpty: that flag stays false while a
		// filter UI is active even when there is nothing to share, clear, or search.
		private fun updateActionButtonsEnabledState(isSourceEmpty: Boolean) {
			val hasContent = !isSourceEmpty
			val isSharing = shareJob?.isActive == true
			val canShareOrClear = hasContent && !isSharing
			binding.searchOutputAction.isEnabled = hasContent
			binding.filterOutputAction.isEnabled = hasContent
			binding.shareOutputAction.isEnabled = canShareOrClear
			binding.clearOutputAction.isEnabled = canShareOrClear
		}

		// The bottom-anchored FAB goes off-screen when the bottom sheet is collapsed.
		// Shift it up by the offset from the expanded position (zero when fully expanded).
		// The output actions row sits in normal layout flow, so it needs no translation.
		private fun updateFabTranslation() {
			val translationY = -(top - anchorOffset).coerceAtLeast(0).toFloat()
			binding.copyDiagnosticsFab.translationY = translationY
		}
	}

/**
 * The collapsed header's height: [floorPx], unless the status block needs more.
 *
 * [chromePx] of the header hang below the window while the sheet is collapsed (see
 * `chromeAboveHeader`), so a block of [statusPx] needs a header of `statusPx + chromePx` to be
 * fully on screen. A block that has not been measured yet ([statusPx] <= 0) keeps the floor.
 *
 * [statusShown] is whether the status block is the header child on show. The header is a
 * ViewFlipper whose other children (the symbol input, the install-progress row) wrap their own
 * content, so while one of those is showing the status block's height keeps the floor too.
 */
internal fun collapsedHeaderHeightPx(
	floorPx: Float,
	statusPx: Float,
	chromePx: Int,
	statusShown: Boolean,
): Float = if (!statusShown || statusPx <= 0f) floorPx else maxOf(floorPx, statusPx + chromePx)

/**
 * The status-block height to size the collapsed header from after one measurement.
 *
 * [measuredPx] as it is, except while a build is narrating: then the header only grows, because
 * Gradle's per-task status lines wrap to a different row count from one task to the next and a
 * header that followed each one made the peek jump through the whole build.
 *
 * @param previousPx what the block was last sized from, or 0 before the first measurement.
 * @param measuredPx what the block measured at just now.
 * @param buildNarrating whether a user build is writing the status line.
 */
internal fun statusHeightAfterMeasure(
	previousPx: Float,
	measuredPx: Float,
	buildNarrating: Boolean,
): Float = if (buildNarrating) maxOf(previousPx, measuredPx) else measuredPx

/** Visible height of the collapsed bottom sheet excluding its transparent status-bar top padding. */
internal fun visibleCollapsedHeightPx(
	peekHeight: Int,
	topPadding: Int,
): Int = (peekHeight - topPadding).coerceAtLeast(0)

/**
 * How many of a view's own pixels are behind the sheet, at the view's bottom.
 *
 * @param viewTop the view's top in the window, where the view is drawn at [scale].
 * @param viewHeight the view's height before scaling.
 * @param sheetTop the top of the sheet's visible part in the window.
 */
internal fun heightBehindSheetPx(
	viewTop: Int,
	viewHeight: Int,
	scale: Float,
	sheetTop: Int,
): Int = (viewHeight - (sheetTop - viewTop) / scale).roundToInt().coerceIn(0, viewHeight)

/** How far the header has collapsed: 0 with the sheet at its peek, 1 from the half-expanded position up. */
internal fun headerCollapseFraction(
	sheetTop: Int,
	collapsedTop: Int,
	halfExpandedTop: Int,
): Float {
	val span = collapsedTop - halfExpandedTop
	if (span <= 0) {
		return if (sheetTop < collapsedTop) 1f else 0f
	}
	return ((collapsedTop - sheetTop).toFloat() / span).coerceIn(0f, 1f)
}
