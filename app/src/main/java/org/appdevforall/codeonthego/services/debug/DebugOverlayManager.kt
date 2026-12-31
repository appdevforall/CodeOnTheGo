package org.appdevforall.codeonthego.services.debug

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.hardware.display.DisplayManagerCompat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.databinding.DebuggerActionsWindowBinding
import org.appdevforall.codeonthego.idetooltips.ActiveTooltip
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.isAtLeastR
import org.appdevforall.codeonthego.utils.isAtLeastT
import org.slf4j.LoggerFactory
import kotlin.math.abs

/**
 * Manages interaction with the actions shown in the debugger overlay window.
 *
 * @author Akash Yadav
 */
class DebugOverlayManager private constructor(
	private val windowManager: WindowManager,
	private val context: Context,
	val attachedDisplayId: Int,
) {
	private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
	private var initialWindowX = 0
	private var initialWindowY = 0
	private var initialTouchX = 0f
	private var initialTouchY = 0f
	private var isDragging = false

	// Inflated by show() and dropped by hide(). DebuggerService keeps this manager while it runs, so a
	// view kept here after hide() would stay in memory, detached (ADFA-7743).
	private var binding: DebuggerActionsWindowBinding? = null

	// The view from a failed show, which later shows reuse. On Android 9 to 12 a failed window root
	// stays registered with AccessibilityManager and keeps its view for good, so every later show
	// reuses that view: a new one would be pinned by the next failure too. From Android 13 a failed
	// root lets go of its view, and only the next show reuses it.
	private var failedLayout: DebuggerActionsWindowBinding? = null

	// Set when a removal threw. The window may still be on screen, and a retry would return without
	// removing it: ViewRootImpl marks itself removed before it detaches the views. So the view is kept
	// for good, and show() adds no second overlay.
	private var removalFailed = false

	/** The overlay's view while it is shown. */
	@VisibleForTesting
	internal val overlayView: View?
		get() = binding?.root

	private val overlayLayoutParams by lazy {
		WindowManager
			.LayoutParams(
				// w =
				WindowManager.LayoutParams.WRAP_CONTENT,
				// h =
				WindowManager.LayoutParams.WRAP_CONTENT,
				// _type =
				WM_OVERLAY_TYPE,
				// _flags =
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
				// _format =
				PixelFormat.TRANSLUCENT,
			).apply {
				gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
			}
	}

	private fun inflate(): DebuggerActionsWindowBinding {
		// noinspection InflateParams
		val layout = DebuggerActionsWindowBinding.inflate(LayoutInflater.from(context))

		val debuggerActions = ActionsRegistry.getInstance().getActions(ActionItem.Location.DEBUGGER_ACTIONS)
		layout.actions.adapter = DebuggerActionsOverlayAdapter(debuggerActions.values.toList())

		layout.dragHandle.root.isLongClickable = true
		layout.dragHandle.root.icon = ContextCompat.getDrawable(context, R.drawable.ic_drag_handle)

		layout.dragHandle.root.setOnTouchListener { v, event ->
			when (event.action) {
				MotionEvent.ACTION_DOWN -> {
					initialWindowX = overlayLayoutParams.x
					initialWindowY = overlayLayoutParams.y
					initialTouchX = event.rawX
					initialTouchY = event.rawY
					isDragging = false
					false
				}

				MotionEvent.ACTION_MOVE -> {
					val deltaX = (event.rawX - initialTouchX).toInt()
					val deltaY = (event.rawY - initialTouchY).toInt()
					if (isDragging || abs(deltaX) > touchSlop || abs(deltaY) > touchSlop) {
						isDragging = true
						v.isPressed = false
						v.parent.requestDisallowInterceptTouchEvent(true)
						overlayLayoutParams.x = initialWindowX + deltaX
						overlayLayoutParams.y = initialWindowY + deltaY
						windowManager.updateViewLayout(layout.root, overlayLayoutParams)
						true
					} else {
						false
					}
				}

				MotionEvent.ACTION_UP -> {
					if (isDragging) {
						isDragging = false
						true
					} else {
						v.performClick()
						false
					}
				}

				MotionEvent.ACTION_CANCEL -> {
					isDragging = false
					false
				}

				else -> {
					false
				}
			}
		}

		layout.dragHandle.root.setOnLongClickListener { view ->
			TooltipManager.showIdeCategoryTooltip(
				context = view.context,
				anchorView = view.rootView,
				tag = TooltipTag.DEBUGGER_ACTION_MOVE,
			)
			true
		}
		return layout
	}

	/**
	 * Shows the overlay, unless it is shown already or the overlay permission is missing. Main thread
	 * only. The view from a failed show is kept and reused by later shows.
	 */
	fun show() {
		if (binding != null) {
			return
		}

		if (!Settings.canDrawOverlays(context)) {
			logger.warn("Overlay permission denied. Skipping debugger overlay window.")

			val state = PermissionsHelper.getOverlayPermissionState(context)
			val message =
				if (state == PermissionsHelper.OverlayPermissionState.UNSUPPORTED) {
					context.getString(R.string.permission_overlay_unsupported_hint)
				} else {
					context.getString(R.string.permission_overlay_restricted_settings_hint, context.getString(R.string.app_name))
				}
			Toast.makeText(context, message, Toast.LENGTH_LONG).show()
			return
		}

		val reused = failedLayout
		val layout = reused ?: inflate()
		// A kept view missed refreshActions() while it was hidden, so its buttons would show old states.
		reused?.actions?.adapter?.notifyDataSetChanged()
		try {
			windowManager.addView(layout.root, overlayLayoutParams)
		} catch (err: RuntimeException) {
			logger.error("Failed to show debugger overlay window", err)
			removeFailedView(layout.root)
			failedLayout = layout
			return
		}
		if (isAtLeastT()) {
			failedLayout = null
		}
		binding = layout
	}

	/**
	 * Removes [view] after its addView failed. Before Android 14, WindowManagerGlobal keeps such a
	 * view, so each failed show would leak one. From Android 14 the view is already gone.
	 */
	private fun removeFailedView(view: View) {
		try {
			windowManager.removeViewImmediate(view)
		} catch (err: IllegalArgumentException) {
			// Android 14 and later: addView removed the view when it failed.
			logger.debug("The overlay view from the failed show was already removed", err)
		} catch (err: IllegalStateException) {
			// The window's root let go of the view before addView threw; the view is removed all the same.
			logger.debug("Removed the overlay view from the failed show", err)
		} catch (err: RuntimeException) {
			logger.error("Failed to remove the overlay view after a failed show", err)
		}
	}

	/**
	 * Removes the overlay's window and lets go of its view. Main thread only. If the removal throws, the
	 * window may stay on screen: the view is then kept for good, and [show] adds no second overlay.
	 */
	fun hide() {
		if (removalFailed) return
		val layout = binding ?: return
		// A tooltip left open over the overlay holds its root view.
		try {
			ActiveTooltip.dismissOver(layout.root)
		} catch (err: RuntimeException) {
			logger.error("Failed to dismiss the tooltip over the debugger overlay", err)
		}
		try {
			// Detaches the root before hide() returns. removeView detaches it on a later message, and
			// a tooltip lookup that resumes in between would still see the root attached and show.
			windowManager.removeViewImmediate(layout.root)
		} catch (err: IllegalArgumentException) {
			// The view is not attached, so nothing is left on screen.
			logger.warn("The debugger overlay window was already removed", err)
		} catch (err: RuntimeException) {
			logger.error("Failed to hide debugger overlay window", err)
			removalFailed = true
			return
		}
		binding = null
	}

	fun refreshActions() {
		// noinspection NotifyDataSetChanged
		binding?.actions?.adapter?.notifyDataSetChanged()
	}

	companion object {
		private val logger = LoggerFactory.getLogger(DebugOverlayManager::class.java)
		private const val WM_OVERLAY_TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

		/** * Create a new [DebugOverlayManager] from the given [Context].
		 *
		 * @param ctx The [Context] to use for creating the [DebugOverlayManager].
		 * @return A new [DebugOverlayManager].
		 */
		fun create(
			ctx: Context,
			displayId: Int = -1,
		): DebugOverlayManager {
			val windowContext =
				run {
					if (displayId == -1) {
						logger.debug("no display id provided. overlay will be shown on default display")
						return@run ctx
					}

					logger.debug("trying to get window context for displayId={}", displayId)
					val displayManager = DisplayManagerCompat.getInstance(ctx)
					val targetDisplay = displayManager.getDisplay(displayId)
					val displayContext =
						if (targetDisplay != null) ctx.createDisplayContext(targetDisplay) else ctx

					if (isAtLeastR()) {
						displayContext.createWindowContext(WM_OVERLAY_TYPE, null)
					} else {
						displayContext
					}
				}

			// IMPORTANT!
			// Wrap the context with a theme, so we could use MaterialButtons!
			val context = ContextThemeWrapper(windowContext, R.style.Theme_AndroidIDE)
			val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

			logger.debug("overlay manager created for display {}", displayId)
			return DebugOverlayManager(
				windowManager = windowManager,
				context = context,
				attachedDisplayId = displayId,
			)
		}
	}
}
