package org.appdevforall.codeonthego.floating.window

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * The rectangle in physical screen pixels where floating windows may sit without overlapping the
 * status bar, navigation bar, or display cutout.
 */
internal data class SafeWindowArea(
	val left: Int,
	val top: Int,
	val right: Int,
	val bottom: Int,
) {
	val width: Int
		get() = (right - left).coerceAtLeast(0)

	val height: Int
		get() = (bottom - top).coerceAtLeast(0)

	/** Full safe area as [WindowBounds], used for maximized windows. */
	fun asBounds(): WindowBounds =
		WindowBounds(
			x = left,
			y = top,
			width = width,
			height = height,
		)

	/** Moves [current] by ([dx], [dy]) while keeping every edge inside this safe area. */
	fun clampDrag(
		current: WindowBounds,
		dx: Float,
		dy: Float,
	): WindowBounds {
		val maxX = (right - current.width).coerceAtLeast(left)
		val maxY = (bottom - current.height).coerceAtLeast(top)
		return current.copy(
			x = (current.x + dx.roundToInt()).coerceIn(left, maxX),
			y = (current.y + dy.roundToInt()).coerceIn(top, maxY),
		)
	}

	/**
	 * Resizes [current] by ([dw], [dh]) while respecting [minWidth]/[minHeight] and never
	 * extending past [right] or [bottom].
	 */
	fun clampResize(
		current: WindowBounds,
		dw: Float,
		dh: Float,
		minWidth: Int,
		minHeight: Int,
	): WindowBounds {
		val maxWidth = (right - current.x).coerceAtLeast(0)
		val maxHeight = (bottom - current.y).coerceAtLeast(0)
		val effectiveMinWidth = minWidth.coerceAtMost(maxWidth)
		val effectiveMinHeight = minHeight.coerceAtMost(maxHeight)
		return current.copy(
			width = (current.width + dw.roundToInt()).coerceIn(effectiveMinWidth, maxWidth),
			height = (current.height + dh.roundToInt()).coerceIn(effectiveMinHeight, maxHeight),
		)
	}

	/**
	 * Fits [bounds] (both size and position) inside this safe area while preserving at least
	 * [minWidth] x [minHeight] when the safe area allows.
	 */
	fun clampBounds(
		bounds: WindowBounds,
		minWidth: Int,
		minHeight: Int,
	): WindowBounds {
		val maxWidth = width
		val maxHeight = height
		val effectiveMinWidth = minWidth.coerceAtMost(maxWidth)
		val effectiveMinHeight = minHeight.coerceAtMost(maxHeight)
		val clampedWidth = bounds.width.coerceIn(effectiveMinWidth, maxWidth)
		val clampedHeight = bounds.height.coerceIn(effectiveMinHeight, maxHeight)
		val maxX = (right - clampedWidth).coerceAtLeast(left)
		val maxY = (bottom - clampedHeight).coerceAtLeast(top)
		return WindowBounds(
			x = bounds.x.coerceIn(left, maxX),
			y = bounds.y.coerceIn(top, maxY),
			width = clampedWidth,
			height = clampedHeight,
		)
	}

	companion object {
		fun fromDisplayAndInsets(
			displayWidth: Int,
			displayHeight: Int,
			leftInset: Int,
			topInset: Int,
			rightInset: Int,
			bottomInset: Int,
		): SafeWindowArea {
			val safeLeft = leftInset.coerceIn(0, displayWidth.coerceAtLeast(0))
			val safeTop = topInset.coerceIn(0, displayHeight.coerceAtLeast(0))
			val safeRight = (displayWidth - rightInset.coerceAtLeast(0)).coerceAtLeast(safeLeft)
			val safeBottom = (displayHeight - bottomInset.coerceAtLeast(0)).coerceAtLeast(safeTop)
			return SafeWindowArea(
				left = safeLeft,
				top = safeTop,
				right = safeRight,
				bottom = safeBottom,
			)
		}

		/**
		 * Reads the live safe area for the current display orientation and system-bar / cutout
		 * insets. Call when needed rather than caching so rotation and nav-bar changes take effect
		 * immediately.
		 */
		fun from(
			context: Context,
			windowManager: WindowManager,
		): SafeWindowArea {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				val metrics = windowManager.currentWindowMetrics
				val displayBounds = metrics.bounds
				val insets =
					metrics.windowInsets.getInsets(
						WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
					)
				return fromDisplayAndInsets(
					displayWidth = displayBounds.width(),
					displayHeight = displayBounds.height(),
					leftInset = insets.left,
					topInset = insets.top,
					rightInset = insets.right,
					bottomInset = insets.bottom,
				)
			}

			val display =
				(context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
					.getDisplay(Display.DEFAULT_DISPLAY)
			val usableSize = Point()
			if (display != null) {
				@Suppress("DEPRECATION")
				display.getSize(usableSize)
			} else {
				val metrics = context.resources.displayMetrics
				usableSize.set(metrics.widthPixels, metrics.heightPixels)
			}
			return fromLegacyDisplay(
				usableWidth = usableSize.x,
				usableHeight = usableSize.y,
				statusBarHeight = statusBarHeightFallback(context),
			)
		}

		/**
		 * Safe area from the pre-API-30 usable display size (`display.getSize`, which already
		 * excludes the navigation bar). On API < 30, `WindowManager` lays out
		 * `FLAG_LAYOUT_IN_SCREEN` overlays relative to the restricted screen frame (already offset
		 * past a left-side navigation bar in `ROTATION_270`), so `left` stays `0` and only the
		 * status bar needs to be inset from the top.
		 */
		fun fromLegacyDisplay(
			usableWidth: Int,
			usableHeight: Int,
			statusBarHeight: Int,
		): SafeWindowArea =
			fromDisplayAndInsets(
				displayWidth = usableWidth,
				displayHeight = usableHeight,
				leftInset = 0,
				topInset = statusBarHeight,
				rightInset = 0,
				bottomInset = 0,
			)

		@SuppressLint("DiscouragedApi", "InternalInsetResource")
		private fun statusBarHeightFallback(context: Context): Int {
			val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
			return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
		}
	}
}
