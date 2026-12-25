package org.appdevforall.codeonthego.activities.editor

import android.app.Activity
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.utils.isSoftInputVisible
import kotlin.math.abs

class FullscreenManager(
	private val contentBinding: ContentEditorBinding,
	private val bottomSheetBehavior: BottomSheetBehavior<out View?>,
	private val closeDrawerAction: () -> Unit,
	private val onFullscreenToggleRequested: () -> Unit,
) {
	private sealed interface FullscreenUiState {
		val isFullscreen: Boolean

		data object Fullscreen : FullscreenUiState {
			override val isFullscreen = true
		}

		data object Windowed : FullscreenUiState {
			override val isFullscreen = false
		}

		companion object {
			fun from(isFullscreen: Boolean): FullscreenUiState = if (isFullscreen) Fullscreen else Windowed
		}
	}

	private sealed interface FullscreenRenderCommand {
		val targetState: FullscreenUiState
		val animate: Boolean

		fun apply(manager: FullscreenManager)

		data class EnterFullscreen(
			override val animate: Boolean,
		) : FullscreenRenderCommand {
			override val targetState = FullscreenUiState.Fullscreen

			override fun apply(manager: FullscreenManager) {
				manager.applyFullscreen(animate)
			}
		}

		data class ExitFullscreen(
			override val animate: Boolean,
		) : FullscreenRenderCommand {
			override val targetState = FullscreenUiState.Windowed

			override fun apply(manager: FullscreenManager) {
				manager.applyNonFullscreen(animate)
			}
		}

		data class Refresh(
			override val targetState: FullscreenUiState,
		) : FullscreenRenderCommand {
			override val animate = false

			override fun apply(manager: FullscreenManager) {
				if (targetState.isFullscreen) {
					manager.applyFullscreen(animate = false)
				} else {
					manager.applyNonFullscreen(animate = false)
				}
			}
		}

		companion object {
			fun resolve(
				currentState: FullscreenUiState,
				targetState: FullscreenUiState,
				animate: Boolean,
			): FullscreenRenderCommand {
				val shouldAnimate = animate && currentState != targetState

				if (!shouldAnimate) {
					return Refresh(targetState)
				}

				return if (targetState.isFullscreen) {
					EnterFullscreen(animate = true)
				} else {
					ExitFullscreen(animate = true)
				}
			}
		}
	}

	private val topBar = contentBinding.editorAppBarLayout
	private val appBarContent = contentBinding.editorAppbarContent
	private val viewContainer = contentBinding.viewContainer
	private val editorContainer = contentBinding.editorContainer
	private val bottomSheet = contentBinding.bottomSheet
	private val fullscreenToggle = contentBinding.btnFullscreenToggle

	private var isBound = false
	private var isTransitioning = false
	private var currentState: FullscreenUiState = FullscreenUiState.Windowed
	private var defaultSkipCollapsed = false
	private var transitionToken = 0L
	private var pendingTransitionToken = 0L
	private var lastVerticalOffset = 0
	private var visibleCollapsedSheetHeight = 0

	private val transitionDurationMs = 350L

	private val clearScrollFlagsRunnable =
		Runnable {
			if (!currentState.isFullscreen) {
				clearScrollFlagsAndRelayout()
			}
		}

	private val offsetListener =
		AppBarLayout.OnOffsetChangedListener { appBarLayout, verticalOffset ->
			lastVerticalOffset = verticalOffset
			val totalScrollRange = appBarLayout.totalScrollRange
			val effectiveScrollRange = if (totalScrollRange > 0) totalScrollRange else appBarLayout.height

			if (effectiveScrollRange > 0) {
				val collapseFraction = abs(verticalOffset).toFloat() / effectiveScrollRange.toFloat()
				appBarContent.alpha = 1f - collapseFraction
			}

			if (!currentState.isFullscreen && verticalOffset == 0) {
				val params = appBarContent.layoutParams as AppBarLayout.LayoutParams
				if (params.scrollFlags != 0) {
					// Post outside the active layout/scroll pass so CoordinatorLayout re-measures
					// viewContainer with totalScrollRange == 0 instead of dropping requestLayout().
					topBar.removeCallbacks(clearScrollFlagsRunnable)
					topBar.post(clearScrollFlagsRunnable)
				}
			}
		}

	private val bottomSheetCallback =
		object : BottomSheetBehavior.BottomSheetCallback() {
			override fun onStateChanged(
				bottomSheetView: View,
				newState: Int,
			) {
				handleBottomSheetStateChange(newState)
			}

			override fun onSlide(
				bottomSheetView: View,
				slideOffset: Float,
			) = Unit
		}

	fun bind() {
		if (isBound) return

		defaultSkipCollapsed = bottomSheetBehavior.skipCollapsed
		bottomSheetBehavior.skipCollapsed = false
		topBar.addOnOffsetChangedListener(offsetListener)
		bottomSheetBehavior.addBottomSheetCallback(bottomSheetCallback)
		bottomSheet.onVisiblePeekHeightChanged = ::updateVisibleCollapsedSheetHeight
		visibleCollapsedSheetHeight = bottomSheet.visibleCollapsedHeight
		fullscreenToggle.setOnClickListener { onFullscreenToggleRequested() }

		isBound = true
	}

	fun destroy() {
		if (!isBound) return

		fullscreenToggle.setOnClickListener(null)
		topBar.removeCallbacks(clearScrollFlagsRunnable)
		topBar.removeOnOffsetChangedListener(offsetListener)
		bottomSheetBehavior.removeBottomSheetCallback(bottomSheetCallback)
		bottomSheet.onVisiblePeekHeightChanged = null
		bottomSheetBehavior.skipCollapsed = defaultSkipCollapsed
		fullscreenToggle.removeCallbacks(clearTransitioningRunnable)
		isTransitioning = false

		isBound = false
	}

	fun render(
		isFullscreen: Boolean,
		animate: Boolean,
	) {
		val targetState = FullscreenUiState.from(isFullscreen)
		val command =
			FullscreenRenderCommand.resolve(
				currentState = currentState,
				targetState = targetState,
				animate = animate,
			)

		currentState = command.targetState
		syncTransitionState(command)
		command.apply(this)
		syncToggleUi(command.targetState)
	}

	private fun setupScrollFlags() {
		appBarContent.updateLayoutParams<AppBarLayout.LayoutParams> {
			scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
				AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS or
				AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP
		}
	}

	private fun handleBottomSheetStateChange(newState: Int) {
		val isCollapsedInWindowedMode =
			newState == BottomSheetBehavior.STATE_COLLAPSED && !currentState.isFullscreen
		val isSheetRevealedWhileFullscreen =
			(
				newState == BottomSheetBehavior.STATE_EXPANDED ||
					newState == BottomSheetBehavior.STATE_HALF_EXPANDED
			) &&
				currentState.isFullscreen &&
				!isTransitioning

		if (isCollapsedInWindowedMode) {
			bottomSheetBehavior.isHideable = false
		}

		if (isSheetRevealedWhileFullscreen) {
			onFullscreenToggleRequested()
		}

		updateEditorBottomMargin(isSheetHidden = newState == BottomSheetBehavior.STATE_HIDDEN)
	}

	private fun syncTransitionState(command: FullscreenRenderCommand) {
		fullscreenToggle.removeCallbacks(clearTransitioningRunnable)

		if (!command.animate) {
			isTransitioning = false
			transitionToken++
			return
		}

		isTransitioning = true
		pendingTransitionToken = ++transitionToken
		fullscreenToggle.postDelayed(clearTransitioningRunnable, transitionDurationMs)
	}

	private fun applyFullscreen(animate: Boolean) {
		closeDrawerAction()

		topBar.removeCallbacks(clearScrollFlagsRunnable)
		setupScrollFlags()
		topBar.setExpanded(false, animate)
		appBarContent.alpha = 0f

		bottomSheetBehavior.isHideable = true

		val activity =
			contentBinding.root.context.let { context ->
				generateSequence(context) { (it as? ContextWrapper)?.baseContext }
					.filterIsInstance<Activity>()
					.firstOrNull()
			}
		val isKeyboardOpen = activity?.let { it.isSoftInputVisible() } ?: false
		val targetState = if (isKeyboardOpen) BottomSheetBehavior.STATE_COLLAPSED else BottomSheetBehavior.STATE_HIDDEN

		if (bottomSheetBehavior.state != targetState) {
			bottomSheetBehavior.state = targetState
		}

		updateEditorBottomMargin(isSheetHidden = targetState == BottomSheetBehavior.STATE_HIDDEN)
	}

	private fun applyNonFullscreen(animate: Boolean) {
		topBar.setExpanded(true, animate)
		appBarContent.alpha = 1f

		if (!animate || lastVerticalOffset == 0) {
			scheduleClearScrollFlags()
		}

		if (bottomSheetBehavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
			bottomSheetBehavior.state = BottomSheetBehavior.STATE_COLLAPSED
		} else {
			bottomSheetBehavior.isHideable = false
		}

		updateEditorBottomMargin(isSheetHidden = false)
	}

	private fun scheduleClearScrollFlags() {
		topBar.removeCallbacks(clearScrollFlagsRunnable)
		if (topBar.isInLayout) {
			topBar.post(clearScrollFlagsRunnable)
		} else {
			clearScrollFlagsAndRelayout()
		}
	}

	private fun clearScrollFlagsAndRelayout() {
		val params = appBarContent.layoutParams as AppBarLayout.LayoutParams
		if (params.scrollFlags != 0) {
			params.scrollFlags = 0
			appBarContent.layoutParams = params
			topBar.requestLayout()
			viewContainer.requestLayout()
		}
	}

	private fun updateVisibleCollapsedSheetHeight(heightPx: Int) {
		visibleCollapsedSheetHeight = heightPx
		updateEditorBottomMargin(isSheetHidden = bottomSheetBehavior.state == BottomSheetBehavior.STATE_HIDDEN)
	}

	private fun updateEditorBottomMargin(isSheetHidden: Boolean) {
		val viewContainerBottomMargin =
			(viewContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
		val targetMargin =
			editorContainerBottomMarginPx(
				visibleCollapsedHeight = visibleCollapsedSheetHeight,
				viewContainerBottomMargin = viewContainerBottomMargin,
				isSheetHidden = isSheetHidden,
			)
		val currentMargin =
			(editorContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin
		if (currentMargin != targetMargin) {
			editorContainer.updateLayoutParams<ViewGroup.MarginLayoutParams> {
				bottomMargin = targetMargin
			}
		}
	}

	private fun syncToggleUi(state: FullscreenUiState) {
		if (state.isFullscreen) {
			fullscreenToggle.setImageResource(R.drawable.ic_fullscreen_exit)
			fullscreenToggle.contentDescription =
				contentBinding.root.context.getString(R.string.desc_exit_fullscreen)
		} else {
			fullscreenToggle.setImageResource(R.drawable.ic_fullscreen)
			fullscreenToggle.contentDescription =
				contentBinding.root.context.getString(R.string.desc_enter_fullscreen)
		}
	}

	private val clearTransitioningRunnable =
		Runnable {
			if (pendingTransitionToken == transitionToken) {
				isTransitioning = false
			}
		}
}

internal fun editorContainerBottomMarginPx(
	visibleCollapsedHeight: Int,
	viewContainerBottomMargin: Int,
	isSheetHidden: Boolean,
): Int = if (isSheetHidden) 0 else (visibleCollapsedHeight - viewContainerBottomMargin).coerceAtLeast(0)
