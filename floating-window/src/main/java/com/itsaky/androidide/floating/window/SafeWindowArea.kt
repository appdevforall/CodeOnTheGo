package com.itsaky.androidide.floating.window

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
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
			if (display == null) {
				val metrics = context.resources.displayMetrics
				return fromDisplayAndInsets(
					displayWidth = metrics.widthPixels,
					displayHeight = metrics.heightPixels,
					leftInset = 0,
					topInset = statusBarHeightFallback(context),
					rightInset = 0,
					bottomInset = 0,
				)
			}
			val realSize = Point()
			val usableSize = Point()
			@Suppress("DEPRECATION")
			display.getRealSize(realSize)
			@Suppress("DEPRECATION")
			display.getSize(usableSize)
			return fromLegacyDisplay(
				realWidth = realSize.x,
				realHeight = realSize.y,
				usableWidth = usableSize.x,
				usableHeight = usableSize.y,
				rotation = display.rotation,
				statusBarHeight = statusBarHeightFallback(context),
			)
		}

		/**
		 * Safe area from the pre-API-30 display sizes: the navigation bar is the gap between the real
		 * and usable size, at the bottom in portrait and on the side in landscape (left when the
		 * display is rotated 270 degrees).
		 */
		fun fromLegacyDisplay(
			realWidth: Int,
			realHeight: Int,
			usableWidth: Int,
			usableHeight: Int,
			rotation: Int,
			statusBarHeight: Int,
		): SafeWindowArea {
			val sideNav = (realWidth - usableWidth).coerceAtLeast(0)
			val bottomNav = (realHeight - usableHeight).coerceAtLeast(0)
			val navOnLeft = rotation == Surface.ROTATION_270
			return fromDisplayAndInsets(
				displayWidth = realWidth,
				displayHeight = realHeight,
				leftInset = if (navOnLeft) sideNav else 0,
				topInset = statusBarHeight,
				rightInset = if (navOnLeft) 0 else sideNav,
				bottomInset = bottomNav,
			)
		}

		@SuppressLint("DiscouragedApi", "InternalInsetResource")
		private fun statusBarHeightFallback(context: Context): Int {
			val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
			return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
		}
	}
}
