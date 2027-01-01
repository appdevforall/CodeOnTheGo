package org.appdevforall.sqlitedebugger

import android.content.Context
import android.view.Gravity
import org.appdevforall.sqlitedebugger.engine.ConditionNotice

/** A [ConditionNotice] at the top of the app's screen, where it leaves the countdown free. */
internal class NoticeWindow(
	private val context: Context,
	screens: AppScreens,
) : NoticeView {
	private val window = MessageWindow(context, screens, Gravity.TOP or Gravity.CENTER_HORIZONTAL)

	override fun show(notice: ConditionNotice) {
		window.prepare()
		val at = notice.at
		window.show(
			when {
				!notice.stuck -> context.getString(R.string.sqlite_debugger_condition_stopped, notice.breakpointId, notice.limitMs)
				at == null -> context.getString(R.string.sqlite_debugger_condition_stuck, notice.breakpointId)
				else -> context.getString(R.string.sqlite_debugger_condition_stuck_at, notice.breakpointId, at)
			},
		)
	}

	override fun hide() = window.hide()
}
