package org.appdevforall.codeonthego.debug

import android.app.Activity
import android.app.ActivityManager
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.os.DeadObjectException
import android.os.RemoteException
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
import org.appdevforall.codeonthego.utils.getTextWithIcon
import org.slf4j.LoggerFactory

/**
 * Starts an app built with Run or Debug so that its VM connects to CoGo's debugger (ADFA-7162). One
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

	// Outlives each session: Try again builds a new one, which must wait for the last one's hung call.
	private val abandonedCall = DebugSession.AbandonedCall()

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
		current?.end()
		val session =
			DebugSession(
				runtime = ProviderRuntime(context, packageName),
				listenPort = JdwpOptions::activeJdwpPort,
				disposeVm = { IDEDebugClientImpl.getInstance()?.disposeVm() },
				startActivity = {
					withContext(Dispatchers.Main.immediate) {
						context.startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
					}
					true
				},
				abandoned = abandonedCall,
			)
		currentPackage = packageName
		current = session

		val result = withContext(Dispatchers.IO) { session.launch() }
		if (result is DebugSession.Result.Failed) {
			// Try again would run the same APK, which crashes the same way: the fix needs a rebuild.
			val retry = result.failure != DebugSession.Failure.STOPPED_WHILE_STARTING
			showFailure(context, packageName, messageOf(context, result.failure), retry)
			return false
		}
		return true
	}

	private fun messageOf(
		context: Context,
		failure: DebugSession.Failure,
	): CharSequence =
		when (failure) {
			DebugSession.Failure.COULD_NOT_REACH -> {
				context.getString(R.string.debug_err_could_not_reach, context.getString(R.string.app_name))
			}

			DebugSession.Failure.DID_NOT_STOP -> {
				context.getString(R.string.debug_err_did_not_stop)
			}

			DebugSession.Failure.STOPPED_WHILE_STARTING -> {
				context.getTextWithIcon(R.string.debug_err_stopped_while_starting, R.drawable.ic_db_startdebugger)
			}

			DebugSession.Failure.START_FAILED -> {
				context.getString(R.string.msg_app_launch_failed)
			}

			DebugSession.Failure.NOT_CONNECTED -> {
				context.getString(R.string.debug_err_not_connected)
			}
		}

	private suspend fun showFailure(
		context: Context,
		packageName: String,
		message: CharSequence,
		retry: Boolean = true,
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
		try {
			checkNotNull(activity) { "No activity in front" }
			val dialog = newMaterialDialogBuilder(activity).setMessage(message)
			if (retry) {
				dialog
					.setPositiveButton(R.string.debug_try_again) { _, _ ->
						IDEApplication.instance.coroutineScope.launch { launch(activity, packageName) }
					}.setNegativeButton(android.R.string.cancel, null)
			} else {
				dialog.setPositiveButton(android.R.string.ok, null)
			}
			dialog.show()
		} catch (e: RuntimeException) {
			// CoGo is not in front (Restart from the overlay), or the activity is going away.
			log.warn("Cannot show the debug launch failure", e)
			Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
		}
	}

	/** The app's target runtime provider, reached through unstable clients only (ADFA-7162). */
	private class ProviderRuntime(
		private val context: Context,
		packageName: String,
	) : DebugSession.Runtime {
		private val authority = packageName + TargetRuntimeContract.AUTHORITY_SUFFIX

		// Unstable: a stable reference would make Android kill CoGo when the app's process dies.
		override fun acquire(): DebugSession.Client? =
			context.contentResolver.acquireUnstableContentProviderClient(authority)?.let(::ProviderClient)

		override fun isDeclared() = context.packageManager.resolveContentProvider(authority, 0) != null

		private inner class ProviderClient(
			private val client: ContentProviderClient,
		) : DebugSession.Client {
			override fun arm(port: Int): DebugSession.ArmReply =
				try {
					val reply = client.call(TargetRuntimeContract.METHOD_ARM_JDWP, port.toString(), null)
					if (reply?.getBoolean(TargetRuntimeContract.KEY_ARMED, false) == true) {
						DebugSession.ArmReply.ARMED
					} else {
						DebugSession.ArmReply.NOT_ARMED
					}
				} catch (e: SecurityException) {
					log.warn("The target runtime refused CoGo", e)
					DebugSession.ArmReply.REFUSED
				} catch (e: RemoteException) {
					DebugSession.ArmReply.DIED
				}

			override fun exit(): DebugSession.ExitReply =
				try {
					client.call(TargetRuntimeContract.METHOD_EXIT_PROCESS, null, null)
					DebugSession.ExitReply.OTHER
				} catch (e: DeadObjectException) {
					DebugSession.ExitReply.DIED
				} catch (e: Exception) {
					log.warn("The exit call failed", e)
					DebugSession.ExitReply.OTHER
				}

			override fun release() {
				client.close()
			}
		}
	}
}

/** CoGo's side of the contract with the target runtime's `TargetRuntimeInstaller`; the values must match. */
internal object TargetRuntimeContract {
	const val AUTHORITY_SUFFIX = ".cotg-target-runtime"
	const val METHOD_ARM_JDWP = "armJdwp"
	const val METHOD_EXIT_PROCESS = "exitProcess"
	const val KEY_ARMED = "armed"
}
