package org.appdevforall.codeonthego.floating.window

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.children
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.model.FloatingTab
import org.appdevforall.codeonthego.floating.ui.FloatingTheme
import org.appdevforall.codeonthego.floating.ui.FloatingWindowChrome
import org.appdevforall.codeonthego.floating.ui.MinimizedBubble
import org.slf4j.LoggerFactory
import kotlin.math.roundToInt

/**
 * A single live floating overlay window: it binds the Compose chrome to its [tab] content, owns the
 * window's [WindowManager.LayoutParams], and translates chrome gestures into live window updates.
 *
 * Keyboard focus follows interaction: the window is non-focusable (touch passes through to apps
 * behind) until tapped, then becomes focusable so the editor's IME attaches. Minimize/maximize/dock
 * transitions are animated.
 */
class FloatingWindow internal constructor(
	private val windowContext: Context,
	private val tab: FloatingTab,
	private val safeAreaProvider: (() -> SafeWindowArea)?,
) {
	constructor(
		windowContext: Context,
		tab: FloatingTab,
	) : this(windowContext, tab, safeAreaProvider = null)

	private val windowManager: WindowManager =
		windowContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
	private val host = FloatingWindowHost()
	private val density = windowContext.resources.displayMetrics.density
	private val minWidthPx = (MIN_WIDTH_DP * density).roundToInt()
	private val minHeightPx = (MIN_HEIGHT_DP * density).roundToInt()
	private val bubbleWidthPx = (BUBBLE_WIDTH_DP * density).roundToInt()
	private val bubbleHeightPx = (BUBBLE_HEIGHT_DP * density).roundToInt()

	private var bounds: WindowBounds = tab.state.bounds
	private var restoreBounds: WindowBounds = tab.state.restoreBounds
	private var lastSafeArea: SafeWindowArea? = null
	private var focusable: Boolean = false
	private var added: Boolean = false
	private var transition: ValueAnimator? = null
	private var exiting: Boolean = false

	private val modeState = mutableStateOf(tab.state.mode)
	private val focusedState = mutableStateOf(false)

	private val params: WindowManager.LayoutParams =
		OverlayLayoutParams.create(tab.state, focusable = false)

	private val contentView: View = tab.content.onCreateView(windowContext, host)

	private val composeView: ComposeView = ComposeView(windowContext)

	private val rootView: OverlayRootView =
		OverlayRootView(windowContext).apply {
			addView(
				composeView,
				FrameLayout.LayoutParams(
					FrameLayout.LayoutParams.MATCH_PARENT,
					FrameLayout.LayoutParams.MATCH_PARENT,
				),
			)
		}

	init {
		// Wire callbacks here (not in the OverlayRootView.apply block above): inside that block the
		// receiver is the View, so `setFocusable`/`id` would resolve to View members, not these.
		rootView.onInsideTouch = { setFocusable(true) }
		rootView.isContentTouch = { rawX, rawY -> isWithinContent(rawX, rawY) }
		rootView.onContentTap = { rootView.post { focusContentAndShowIme() } }
		rootView.onViewportChanged = { onViewportChanged() }
		rootView.touchFilter = DockingManager.touchFilter?.invoke(windowContext)
		composeView.setContent { this@FloatingWindow.Content() }
	}

	val id: String
		get() = tab.id

	internal val currentBounds: WindowBounds
		get() = WindowBounds(params.x, params.y, params.width, params.height)

	fun show() {
		if (added) return
		val safeArea = currentSafeArea()
		if (safeArea.width > 0 && safeArea.height > 0) {
			lastSafeArea = safeArea
			val target = targetBoundsForMode(safeArea)
			applyBounds(target)
			restoreBounds =
				if (modeState.value == WindowMode.NORMAL) {
					target
				} else {
					safeArea.clampBounds(restoreBounds, minWidthPx, minHeightPx)
				}
		}
		host.attach(rootView)
		ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
			onViewportChanged()
			insets
		}
		runCatching { windowManager.addView(rootView, params) }
			.onSuccess { added = true }
			.onFailure {
				ViewCompat.setOnApplyWindowInsetsListener(rootView, null)
				log.error("Failed to add floating window {}", id, it)
			}
	}

	fun dismiss() {
		transition?.cancel()
		ViewCompat.setOnApplyWindowInsetsListener(rootView, null)
		rootView.onViewportChanged = null
		if (added) {
			runCatching { windowManager.removeView(rootView) }
			added = false
		}
		(contentView.parent as? ViewGroup)?.removeView(contentView)
		host.destroy()
		tab.content.onDestroyView()
	}

	/**
	 * Re-fits this window into the current safe area after a rotation, configuration change, or
	 * system-bar inset change.
	 */
	internal fun onViewportChanged() {
		if (!added || exiting) return
		val safeArea = currentSafeArea()
		if (safeArea.width <= 0 || safeArea.height <= 0) return
		if (safeArea == lastSafeArea) return
		lastSafeArea = safeArea
		val target = targetBoundsForMode(safeArea)
		restoreBounds =
			if (modeState.value == WindowMode.NORMAL) {
				target
			} else {
				safeArea.clampBounds(restoreBounds, minWidthPx, minHeightPx)
			}
		if (target == currentBounds && target == bounds) return
		transition?.cancel()
		applyBounds(target)
		if (modeState.value == WindowMode.NORMAL) {
			DockingManager.updateBounds(id, target)
		}
	}

	private fun targetBoundsForMode(safeArea: SafeWindowArea): WindowBounds =
		when (modeState.value) {
			WindowMode.MAXIMIZED -> safeArea.asBounds()
			WindowMode.MINIMIZED -> clampBubbleBounds(safeArea)
			WindowMode.NORMAL -> safeArea.clampBounds(bounds, minWidthPx, minHeightPx)
		}

	private fun currentSafeArea(): SafeWindowArea = safeAreaProvider?.invoke() ?: SafeWindowArea.from(windowContext, windowManager)

	internal fun moveBy(
		dx: Float,
		dy: Float,
	) {
		if (modeState.value == WindowMode.MAXIMIZED) return
		val moved = currentSafeArea().clampDrag(currentResolvedBounds(), dx, dy)
		params.x = moved.x
		params.y = moved.y
		bounds = bounds.copy(x = params.x, y = params.y)
		if (modeState.value == WindowMode.MINIMIZED) {
			restoreBounds = restoreBounds.copy(x = params.x, y = params.y)
		}
		safeUpdate()
	}

	internal fun resizeBy(
		dw: Float,
		dh: Float,
	) {
		if (modeState.value != WindowMode.NORMAL) return
		val current = currentResolvedBounds()
		val resized = currentSafeArea().clampResize(current, dw, dh, minWidthPx, minHeightPx)
		params.width = resized.width
		params.height = resized.height
		bounds = bounds.copy(width = params.width, height = params.height)
		safeUpdate()
	}

	private fun commitBounds() {
		if (modeState.value == WindowMode.NORMAL) {
			DockingManager.updateBounds(id, bounds)
		}
	}

	internal fun minimize() {
		if (modeState.value == WindowMode.NORMAL) {
			restoreBounds = bounds
		}
		setFocusable(false)
		modeState.value = WindowMode.MINIMIZED
		DockingManager.setMode(id, WindowMode.MINIMIZED)
		val target = clampBubbleBounds(currentSafeArea())
		bounds = target
		animateBoundsTo(target)
	}

	private fun clampBubbleBounds(safeArea: SafeWindowArea): WindowBounds {
		val bubble = WindowBounds(params.x, params.y, bubbleWidthPx, bubbleHeightPx)
		return safeArea.clampBounds(bubble, bubbleWidthPx, bubbleHeightPx)
	}

	internal fun restore() {
		modeState.value = WindowMode.NORMAL
		val target = currentSafeArea().clampBounds(restoreBounds, minWidthPx, minHeightPx)
		restoreBounds = target
		bounds = target
		DockingManager.setMode(id, WindowMode.NORMAL)
		animateBoundsTo(target) {
			DockingManager.updateBounds(id, target)
		}
	}

	internal fun toggleMaximize() {
		if (modeState.value == WindowMode.MAXIMIZED) {
			restore()
			return
		}
		if (modeState.value == WindowMode.NORMAL) {
			restoreBounds = bounds
		}
		modeState.value = WindowMode.MAXIMIZED
		DockingManager.setMode(id, WindowMode.MAXIMIZED)
		val target = currentSafeArea().asBounds()
		bounds = target
		animateBoundsTo(target)
	}

	private fun applyBounds(target: WindowBounds) {
		bounds = target
		params.x = target.x
		params.y = target.y
		params.width = target.width
		params.height = target.height
		safeUpdate()
	}

	private fun currentResolvedBounds(): WindowBounds {
		val safeArea = currentSafeArea()
		val w = if (params.width >= 0) params.width else safeArea.width
		val h = if (params.height >= 0) params.height else safeArea.height
		return WindowBounds(params.x, params.y, w, h)
	}

	private fun animateBoundsTo(
		target: WindowBounds,
		onEnd: () -> Unit = {},
	) {
		if (!added) {
			applyBounds(target)
			onEnd()
			return
		}
		transition?.cancel()
		val start = currentResolvedBounds()
		transition =
			ValueAnimator.ofFloat(0f, 1f).apply {
				duration = TRANSITION_MS
				interpolator = DecelerateInterpolator()
				addUpdateListener { animator ->
					val fraction = animator.animatedValue as Float
					params.x = lerp(start.x, target.x, fraction)
					params.y = lerp(start.y, target.y, fraction)
					params.width = lerp(start.width, target.width, fraction)
					params.height = lerp(start.height, target.height, fraction)
					safeUpdate()
				}
				addListener(endListener(onEnd))
				start()
			}
	}

	internal fun close() = animateExit { DockingManager.close(id) }

	private fun animateExit(onEnd: () -> Unit) {
		if (!added) {
			onEnd()
			return
		}
		exiting = true
		transition?.cancel()
		transition =
			ValueAnimator.ofFloat(params.alpha, 0f).apply {
				duration = EXIT_MS
				addUpdateListener { animator ->
					params.alpha = animator.animatedValue as Float
					safeUpdate()
				}
				addListener(endListener(onEnd))
				start()
			}
	}

	private fun lerp(
		from: Int,
		to: Int,
		fraction: Float,
	): Int = (from + (to - from) * fraction).roundToInt()

	private fun endListener(onEnd: () -> Unit): AnimatorListenerAdapter =
		object : AnimatorListenerAdapter() {
			private var cancelled = false

			override fun onAnimationCancel(animation: Animator) {
				cancelled = true
			}

			override fun onAnimationEnd(animation: Animator) {
				if (!cancelled) onEnd()
			}
		}

	private fun setFocusable(value: Boolean) {
		if (focusable == value) return
		focusable = value
		focusedState.value = value
		refreshFlags()
		if (!value) {
			hideIme()
			rootView.clearFocus()
		}
	}

	/** Also for a change of [DockingManager.secure] while the window shows. */
	internal fun refreshFlags() {
		params.flags = OverlayLayoutParams.flagsFor(focusable)
		safeUpdate()
	}

	private fun hideIme() {
		val imm = windowContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
		imm?.hideSoftInputFromWindow(rootView.windowToken, 0)
	}

	private fun isWithinContent(
		rawX: Float,
		rawY: Float,
	): Boolean {
		val location = IntArray(2)
		contentView.getLocationOnScreen(location)
		val inEditor =
			rawX >= location[0] && rawX <= location[0] + contentView.width &&
				rawY >= location[1] && rawY <= location[1] + contentView.height
		if (!inEditor) return false
		if (modeState.value == WindowMode.MAXIMIZED) return true

		// Exclude the resize-handle corner (bottom-right of the window): it overlays the editor, so
		// without this, grabbing it to resize registers as a tap on the editor and pops the keyboard.
		val handlePx = RESIZE_HANDLE_DP * density
		val rootLocation = IntArray(2)
		rootView.getLocationOnScreen(rootLocation)
		val handleLeft = rootLocation[0] + rootView.width - handlePx
		val handleTop = rootLocation[1] + rootView.height - handlePx
		return rawX < handleLeft || rawY < handleTop
	}

	private fun focusContentAndShowIme() {
		contentView.requestFocus()
		val target = contentView.findFocus() ?: contentView
		val imm = windowContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
		imm?.showSoftInput(target, 0)
	}

	private fun safeUpdate() {
		if (!added) return
		runCatching { windowManager.updateViewLayout(rootView, params) }
			.onFailure { log.error("Failed to update floating window {}", id, it) }
	}

	@Composable
	private fun Content() {
		FloatingTheme {
			Crossfade(
				targetState = modeState.value == WindowMode.MINIMIZED,
				animationSpec = tween(TRANSITION_MS.toInt()),
				label = "floating-window-mode",
			) { minimized ->
				if (minimized) {
					MinimizedBubble(
						title = tab.content.title,
						onRestore = ::restore,
						onDrag = ::moveBy,
						onDragStop = ::commitBounds,
					)
				} else {
					FloatingWindowChrome(
						title = tab.content.title,
						focused = focusedState.value,
						maximized = modeState.value == WindowMode.MAXIMIZED,
						onDrag = ::moveBy,
						onDragStop = ::commitBounds,
						onResize = ::resizeBy,
						onResizeStop = ::commitBounds,
						onMinimize = ::minimize,
						onToggleMaximize = ::toggleMaximize,
						onDock = { animateExit { DockingManager.dock(id) } },
						onClose = ::close,
						actions = tab.content.actions,
						onControlLongPress = tab.content.onChromeControlLongPress,
						busy = tab.content.busy,
						content = { EditorContent() },
					)
				}
			}
		}
	}

	@Composable
	private fun EditorContent() {
		AndroidView(
			factory = {
				(contentView.parent as? ViewGroup)?.removeView(contentView)
				contentView
			},
			modifier = Modifier.fillMaxSize(),
		)
	}

	companion object {
		private val log = LoggerFactory.getLogger(FloatingWindow::class.java)
		private const val MIN_WIDTH_DP = 200f
		private const val MIN_HEIGHT_DP = 140f
		private const val RESIZE_HANDLE_DP = 32f
		private const val BUBBLE_WIDTH_DP = 200f
		private const val BUBBLE_HEIGHT_DP = 52f
		private const val TRANSITION_MS = 200L
		private const val EXIT_MS = 150L
	}
}

/**
 * Root view of a floating window. Reports the first touch inside so the host can enable keyboard
 * focus, and whether a touch landed within the content (vs the chrome).
 */
@SuppressLint("ViewConstructor")
internal class OverlayRootView(
	context: Context,
) : FrameLayout(context) {
	var onInsideTouch: (() -> Unit)? = null
	var isContentTouch: ((Float, Float) -> Boolean)? = null
	var onContentTap: (() -> Unit)? = null
	var onViewportChanged: (() -> Unit)? = null

	/** See [DockingManager.touchFilter]. */
	var touchFilter: ((MotionEvent, (MotionEvent) -> Boolean) -> Boolean)? = null

	override fun onConfigurationChanged(newConfig: Configuration) {
		super.onConfigurationChanged(newConfig)
		onViewportChanged?.invoke()
	}

	override fun dispatchTouchEvent(event: MotionEvent): Boolean {
		val filter = touchFilter ?: return dispatchToContent(event)
		return filter(event, ::dispatchToContent)
	}

	private fun dispatchToContent(event: MotionEvent): Boolean {
		if (event.action == MotionEvent.ACTION_DOWN) {
			onInsideTouch?.invoke()
			if (isContentTouch?.invoke(event.rawX, event.rawY) == true && !isOverContent(event)) {
				onContentTap?.invoke()
			}
		}
		return super.dispatchTouchEvent(event)
	}

	/** Whether the touch is on a view over the content, such as the editor's error box. The content is in the first child. */
	private fun isOverContent(event: MotionEvent): Boolean =
		children.drop(1).any { event.x >= it.x && event.x < it.x + it.width && event.y >= it.y && event.y < it.y + it.height }
}
