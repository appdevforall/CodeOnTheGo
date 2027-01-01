package org.appdevforall.sqlitedebugger

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * A text in a small window over the app's screen, which needs no permission. It belongs to the thread that
 * adds it, so it is drawn while the main thread is held. With no activity there is nothing to show it over.
 */
internal class MessageWindow(
	private val context: Context,
	private val screens: AppScreens,
	gravity: Int,
) {
	private var view: TextView? = null

	/** The window it is over, and that window's manager, while it is shown. */
	private var host: IBinder? = null
	private var manager: WindowManager? = null

	private val params =
		WindowManager
			.LayoutParams(
				// WRAP_CONTENT would make it 320 dp wide at most, too narrow for large text when the screen is low.
				WindowManager.LayoutParams.MATCH_PARENT,
				WindowManager.LayoutParams.WRAP_CONTENT,
				WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
				PixelFormat.TRANSLUCENT,
			).also { it.gravity = gravity }

	/** Call before [show], while there is memory. */
	fun prepare() {
		if (view != null) return
		val padding = (24 * context.resources.displayMetrics.density).toInt()
		// StrictMode reports a view made with the application's context, and an app can have set it to end the process.
		val viewContext = context.createConfigurationContext(context.resources.configuration)
		view =
			TextView(viewContext).apply {
				setPadding(padding, padding, padding, padding)
				setTextColor(Color.WHITE)
				setBackgroundColor(BACKGROUND)
				gravity = Gravity.CENTER
			}
	}

	fun show(text: String) {
		val view = view ?: return
		view.text = text
		val activity = screens.top()
		// The user can change the font size after prepare().
		if (activity != null) {
			val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, activity.resources.displayMetrics)
			view.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
		}
		val token = activity?.let(AppScreens::windowToken)
		if (token == host) return
		hide()
		if (activity == null || token == null) return
		params.token = token
		activity.windowManager.addView(view, params)
		manager = activity.windowManager
		host = token
	}

	fun hide() {
		val shownBy = manager ?: return
		manager = null
		host = null
		try {
			shownBy.removeViewImmediate(view)
		} catch (_: IllegalArgumentException) {
			// Android took it away with its activity, as when the phone is turned.
		}
	}

	private companion object {
		/** Dark red; white text on it has a contrast of over 8 to 1. */
		const val BACKGROUND = 0xFF8B0000.toInt()

		const val TEXT_SP = 16f
	}
}
