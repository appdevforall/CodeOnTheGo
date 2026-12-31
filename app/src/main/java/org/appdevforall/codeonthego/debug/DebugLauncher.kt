package org.appdevforall.codeonthego.debug

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.DialogUtils.newMaterialDialogBuilder
import org.slf4j.LoggerFactory

/**
 * Starts an app built with Run or Debug so that its VM connects to CoGo's debugger (ADFA-7720). One
 * session at a time; [DebugSession] holds the steps.
 */
object DebugLauncher {
	private val log = LoggerFactory.getLogger(DebugLauncher::class.java)

	/** The session of the last launch, read by the debug client when a VM connects or goes. */
	@Volatile
	var current: DebugSession? = null
		private set

	/** The app of [current]. Outlives the editor that launched it. */
	@Volatile
	var currentPackage: String? = null
		private set

	private val launching = Mutex()

	/** Whether an app is being launched; not while the card waits. Debug checks this before it builds. */
	val isLaunching: Boolean
		get() = launching.isLocked

	/**
	 * Launches [packageName] for debugging. On failure shows a message with Try again on the CoGo
	 * screen in front, or a toast without one. Returns whether the VM attached.
	 */
	suspend fun launch(
		context: Context,
		packageName: String,
	): Boolean {
		val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
		if (launchIntent == null) {
			showFailure(context, packageName, context.getString(R.string.msg_app_launch_failed))
			return false
		}
		if (launching.isLocked) return refuseSecondLaunch(context)
		// The card waits outside the lock, and a newer launch replaces it: Android can destroy a stopped
		// card that nobody then answers, which would hold the lock until CoGo's process ends.
		DebugAppCard.dismiss()
		// After the install and before the memory check; Run never comes here. On IO: the first
		// read of the card's preferences reads a file.
		val showCard = withContext(Dispatchers.IO) { DebugAppCard.shouldShow(context, packageName) }
		if (showCard && !DebugAppCard.ask(context, packageName)) return false
		// One launch at a time: a second Restart or Debug tap would race this one.
		if (!launching.tryLock()) return refuseSecondLaunch(context)
		try {
			return launchSession(context.applicationContext, packageName, launchIntent)
		} finally {
			launching.unlock()
		}
	}

	private suspend fun refuseSecondLaunch(context: Context): Boolean {
		log.info("A debug launch is already running")
		withContext(Dispatchers.Main.immediate) {
			Toast.makeText(context.applicationContext, R.string.debug_err_launch_running, Toast.LENGTH_SHORT).show()
		}
		return false
	}

	private fun isLowMemory(context: Context): Boolean {
		val info = ActivityManager.MemoryInfo()
		context.getSystemService<ActivityManager>()?.getMemoryInfo(info)
		return info.lowMemory
	}

	// [context] is the application context: the session can outlive the activity that asked for it.
	private suspend fun launchSession(
		context: Context,
		packageName: String,
		launchIntent: Intent,
	): Boolean {
		// Before ending the attached session: a Restart refused for memory leaves it attached and held.
		if (isLowMemory(context)) {
			showFailure(context, packageName, context.getString(R.string.debug_err_low_memory))
			return false
		}
		lateinit var session: DebugSession
		session =
			DebugSession(
				app = InstalledApp(context, packageName),
				listenPort = JdwpOptions::activeJdwpPort,
				replacePrevious = {
					current?.end()
					currentPackage = packageName
					current = session
				},
				wakeForMessages = { IDEDebugClientImpl.getInstance()?.wakeForMessages() },
				endVm = { IDEDebugClientImpl.getInstance()?.endVm() },
				startActivity = {
					withContext(Dispatchers.Main.immediate) {
						context.startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
					}
					true
				},
			)

		val result =
			withContext(Dispatchers.IO) {
				TargetRuntimeMessages.answeringPort(context, session::answerFor) { session.launch() }
			}
		if (result is DebugSession.Result.Failed) {
			// Only COULD_NOT_REACH takes the app name; the other messages ignore the extra argument.
			val message = context.getString(messageOf(result.failure), context.getString(R.string.app_name))
			showFailure(context, packageName, message)
			return false
		}
		return true
	}

	private fun messageOf(failure: DebugSession.Failure) =
		when (failure) {
			DebugSession.Failure.COULD_NOT_REACH -> R.string.debug_err_could_not_reach
			DebugSession.Failure.DID_NOT_STOP -> R.string.debug_err_did_not_stop
			DebugSession.Failure.START_FAILED -> R.string.msg_app_launch_failed
			DebugSession.Failure.NOT_CONNECTED -> R.string.debug_err_not_connected
		}

	private suspend fun showFailure(
		context: Context,
		packageName: String,
		message: String,
	) = withContext(Dispatchers.Main.immediate) {
		log.info("Debug launch of {} failed: {}", packageName, message)
		// The screen in front, not the one that asked: that one may have been recreated meanwhile.
		// foregroundActivity keeps a stopped screen, so a dialog there is unseen (Restart from the overlay).
		val inFront =
			ProcessLifecycleOwner
				.get()
				.lifecycle.currentState
				.isAtLeast(Lifecycle.State.STARTED)
		val activity =
			(IDEApplication.instance.foregroundActivity ?: context as? Activity)
				?.takeUnless { !inFront || it.isFinishing || it.isDestroyed }
		val appContext = context.applicationContext
		try {
			checkNotNull(activity) { "No activity in front" }
			newMaterialDialogBuilder(activity)
				.setMessage(message)
				.setPositiveButton(R.string.debug_try_again) { _, _ ->
					IDEApplication.instance.coroutineScope.launch { launch(appContext, packageName) }
				}.setNegativeButton(android.R.string.cancel, null)
				.show()
		} catch (e: RuntimeException) {
			// CoGo is not in front (Restart from the overlay), or the activity is going away.
			log.warn("Cannot show the debug launch failure", e)
			Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
		}
	}
}
