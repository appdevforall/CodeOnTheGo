package com.itsaky.androidide.floating.window

import android.app.Activity
import android.content.Context
import android.view.WindowManager
import kotlin.math.roundToInt

/** Computes sensible initial bounds for a newly undocked window, cascading multiple windows. */
object InitialBounds {
	private const val WIDTH_FRACTION = 0.72f
	private const val HEIGHT_FRACTION = 0.6f
	private const val CASCADE_STEP_DP = 28f
	private const val CASCADE_WRAP = 6

	fun cascaded(
		context: Context,
		index: Int,
	): WindowBounds {
		val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
		val rootView = (context as? Activity)?.window?.decorView
		val safeArea = SafeWindowArea.from(context, windowManager, rootView)
		return cascaded(safeArea, context.resources.displayMetrics.density, index)
	}

	internal fun cascaded(
		safeArea: SafeWindowArea,
		density: Float,
		index: Int,
	): WindowBounds {
		val width = (safeArea.width * WIDTH_FRACTION).roundToInt()
		val height = (safeArea.height * HEIGHT_FRACTION).roundToInt()
		val step = (CASCADE_STEP_DP * density).roundToInt() * index.mod(CASCADE_WRAP)
		val baseX = safeArea.left + (safeArea.width - width) / 2
		val baseY = safeArea.top + (safeArea.height - height) / 2
		val maxX = (safeArea.right - width).coerceAtLeast(safeArea.left)
		val maxY = (safeArea.bottom - height).coerceAtLeast(safeArea.top)
		return WindowBounds(
			x = (baseX + step).coerceIn(safeArea.left, maxX),
			y = (baseY + step).coerceIn(safeArea.top, maxY),
			width = width,
			height = height,
		)
	}
}
