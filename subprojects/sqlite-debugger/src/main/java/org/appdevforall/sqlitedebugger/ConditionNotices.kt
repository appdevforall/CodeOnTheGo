package org.appdevforall.sqlitedebugger

import android.os.Handler
import android.util.Log
import org.appdevforall.sqlitedebugger.engine.ConditionNotice

/** Shows the user a text. Each function is called on the thread of [ConditionNotices]' handler. */
internal interface NoticeView {
	fun show(notice: ConditionNotice)

	fun hide()
}

/**
 * Tells the user that a breakpoint's condition took too long (ADFA-7872): over the app's screen, and with the next answer to a client
 * of the debugger.
 */
internal class ConditionNotices(
	private val handler: Handler,
	private val view: NoticeView,
) : (ConditionNotice) -> Unit {
	private val untold = ArrayDeque<String>()

	/** Used on [handler]'s thread only: what still runs, by [ConditionNotice.runId]. */
	private val stuck = LinkedHashMap<Long, ConditionNotice>()
	private val hide = Runnable { guarded(view::hide) }

	override fun invoke(notice: ConditionNotice) {
		if (notice.stuck || notice.limitMs > 0) {
			synchronized(untold) {
				if (untold.size == MAX_UNTOLD) untold.removeFirst()
				untold.addLast(text(notice))
			}
		}
		handler.post { shown(notice) }
	}

	/** What no client has been told yet; each text is returned once. */
	fun take(): List<String> = synchronized(untold) { untold.toList().also { untold.clear() } }

	private fun shown(notice: ConditionNotice) {
		handler.removeCallbacks(hide)
		if (notice.stuck) stuck[notice.runId] = notice else stuck.remove(notice.runId)
		// One that the app still waits for matters more than one that has ended.
		val waiting = stuck.values.lastOrNull()
		if (waiting == null && notice.limitMs == 0) {
			hide.run()
			return
		}
		guarded { view.show(waiting ?: notice) }
		if (waiting == null) handler.postDelayed(hide, SHOW_MS)
	}

	/** A notice that cannot be shown must not harm the app. */
	private inline fun guarded(block: () -> Unit) {
		try {
			block()
		} catch (t: Throwable) {
			Log.w("SqliteDebugger", "could not show a notice", t)
		}
	}

	companion object {
		const val SHOW_MS = 10_000L
		const val MAX_UNTOLD = 20

		fun text(n: ConditionNotice) =
			if (n.stuck) {
				"The condition of breakpoint ${n.breakpointId} does not end, and the debugger could not stop it. " +
					"The app's thread ${n.threadName} waits for it${n.at?.let { ", at $it" }.orEmpty()}. " +
					"The breakpoint is off now. If this does not end, restart the app." +
					if (n.network) " It waits for the network: give the app's network calls a connect and a read timeout." else ""
			} else {
				"The condition of breakpoint ${n.breakpointId} took longer than ${n.limitMs} ms. The statement ran without a pause, and " +
					"the breakpoint is off. enable_breakpoint turns it on; condition_timeout_ms of set_breakpoint allows more time."
			}
	}
}
