package org.appdevforall.sqlitedebugger

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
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

/** The countdown over the app's screen. */
internal class CountdownWindow(
	private val context: Context,
	screens: AppScreens,
) : CountdownWarning {
	private val window = MessageWindow(context, screens, Gravity.CENTER)
	private var texts: List<String> = emptyList()

	override fun prepare(seconds: Int) {
		if (texts.isNotEmpty()) return
		texts = (0..seconds).map { context.getString(R.string.sqlite_debugger_countdown, it) }
		window.prepare()
	}

	override fun show(secondsLeft: Int) = window.show(texts[secondsLeft])

	override fun hide() = window.hide()
}
