package org.appdevforall.sqlitedebugger

import android.os.Handler
import android.os.Process
import android.util.Log
import org.appdevforall.sqlitedebugger.engine.StrandedListener
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Shows the user the seconds left. Each function is called on the countdown's thread. */
internal interface CountdownWarning {
	fun prepare(seconds: Int)

	fun show(secondsLeft: Int)

	fun hide()
}

/**
 * Gives Code on the Go [SECONDS] to come back while the app is stranded at a paused statement, then crashes the app
 * (ADFA-7872, step 5). Not resumed instead: the statement could be the one the user meant to stop.
 *
 * Counts ticks, not time: Android can freeze an app in the background, and a deadline would have passed when the user
 * comes back to it, before the warning was seen.
 */
internal class StrandedCountdown(
	private val handler: Handler,
	private val warning: CountdownWarning,
	private val crash: StrandedCrash,
) : StrandedListener {
	@Volatile private var stranded = false

	/** Used on [handler]'s thread only. */
	private var secondsLeft = 0

	// Kept, so that a countdown allocates as little as it can: the app may be out of memory.
	private val prepare =
		Runnable {
			guarded { crash.prepare() }
			guarded { warning.prepare(SECONDS) }
		}
	private val restart = Runnable { restart() }
	private val tick = Runnable { tick() }

	override fun prepare() {
		handler.post(prepare)
	}

	override fun onStranded(stranded: Boolean) {
		this.stranded = stranded
		handler.post(restart)
	}

	private fun restart() {
		handler.removeCallbacks(tick)
		secondsLeft = SECONDS
		tick()
	}

	private fun tick() {
		if (!stranded) {
			guarded { warning.hide() }
			return
		}
		if (secondsLeft == 0) crash.now()
		guarded { warning.show(secondsLeft) }
		secondsLeft--
		handler.postDelayed(tick, 1000)
	}

	/** A warning that cannot be shown, for lack of memory or of a screen, must not end the countdown. */
	private inline fun guarded(block: () -> Unit) {
		try {
			block()
		} catch (t: Throwable) {
			Log.w("SqliteDebugger", "could not update the countdown", t)
		}
	}

	companion object {
		const val SECONDS = 30
	}
}

/** Thrown to end the app; its message is the note in the crash report. */
internal class CodeOnTheGoClosedError(
	message: String,
) : Error(message)

/** Ends the app with a [CodeOnTheGoClosedError]. */
internal class StrandedCrash(
	private val kill: () -> Unit = { Process.killProcess(Process.myPid()) },
	private val killAfterMs: Long = 5000,
) {
	private val crashing = CountDownLatch(1)
	private var error: CodeOnTheGoClosedError? = null

	/** Call before [now], while there is memory. */
	fun prepare() {
		if (error != null) return
		// An app's own handler for uncaught exceptions can swallow the error, or wait for the paused statement.
		thread(name = "sqlite-debugger-crash", isDaemon = true) {
			crashing.await()
			Thread.sleep(killAfterMs)
			kill()
		}
		error =
			CodeOnTheGoClosedError(
				"The database debugger ended this app on purpose. An SQL breakpoint had paused a statement, Code on the Go closed, " +
					"and it did not come back within ${StrandedCountdown.SECONDS} seconds. The paused statement did not run.",
			)
	}

	fun now(): Nothing {
		prepare()
		crashing.countDown()
		throw error!!
	}
}
