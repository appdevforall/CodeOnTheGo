package org.appdevforall.sqlitedebugger

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.CopyOnWriteArrayList

/** The app's activities, the one resumed last at the end. */
internal class AppScreens : Application.ActivityLifecycleCallbacks {
	private val activities = CopyOnWriteArrayList<Activity>()

	/**
	 * The one to show a window over, from any thread. A statement can be paused in the onCreate or onResume of an
	 * activity that has no window yet, while the one before is still on the screen: that one is taken.
	 */
	fun top(): Activity? = activities.lastOrNull { windowToken(it) != null }

	override fun onActivityCreated(
		activity: Activity,
		savedInstanceState: Bundle?,
	) {
		activities.add(activity)
	}

	override fun onActivityResumed(activity: Activity) {
		activities.remove(activity)
		activities.add(activity)
	}

	override fun onActivityDestroyed(activity: Activity) {
		activities.remove(activity)
	}

	override fun onActivityStarted(activity: Activity) = Unit

	override fun onActivityPaused(activity: Activity) = Unit

	override fun onActivityStopped(activity: Activity) = Unit

	override fun onActivitySaveInstanceState(
		activity: Activity,
		outState: Bundle,
	) = Unit

	companion object {
		fun windowToken(activity: Activity): IBinder? = activity.window?.peekDecorView()?.windowToken
	}
}

/**
 * The countdown as a small window over the app's screen, which needs no permission. It belongs to the thread that
 * adds it, so it is drawn while the main thread is held. With no activity there is nothing to show it over.
 */
internal class CountdownWindow(
	private val context: Context,
	private val screens: AppScreens,
) : CountdownWarning {
	private var view: TextView? = null
	private var texts: List<String> = emptyList()

	/** The window it is over, and that window's manager, while it is shown. */
	private var host: IBinder? = null
	private var manager: WindowManager? = null

	private val params =
		WindowManager
			.LayoutParams(
				WindowManager.LayoutParams.WRAP_CONTENT,
				WindowManager.LayoutParams.WRAP_CONTENT,
				WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
				PixelFormat.TRANSLUCENT,
			).apply { gravity = Gravity.CENTER }

	override fun prepare(seconds: Int) {
		if (view != null) return
		texts = (0..seconds).map { context.getString(R.string.sqlite_debugger_countdown, it) }
		val padding = (24 * context.resources.displayMetrics.density).toInt()
		// StrictMode reports a view made with the application's context, and an app can have set it to end the process.
		val viewContext = context.createConfigurationContext(context.resources.configuration)
		view =
			TextView(viewContext).apply {
				setPadding(padding, padding, padding, padding)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
				setTextColor(Color.WHITE)
				setBackgroundColor(BACKGROUND)
				gravity = Gravity.CENTER
			}
	}

	override fun show(secondsLeft: Int) {
		val view = view ?: return
		view.text = texts[secondsLeft]
		val activity = screens.top()
		val token = activity?.let(AppScreens::windowToken)
		if (token == host) return
		hide()
		if (activity == null || token == null) return
		params.token = token
		activity.windowManager.addView(view, params)
		manager = activity.windowManager
		host = token
	}

	override fun hide() {
		val shownBy = manager ?: return
		manager = null
		host = null
		shownBy.removeViewImmediate(view)
	}

	private companion object {
		/** Dark red; white text on it has a contrast of over 8 to 1. */
		const val BACKGROUND = 0xFF8B0000.toInt()
	}
}
