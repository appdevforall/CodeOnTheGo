package org.appdevforall.codeonthego.services.debug

import android.app.Activity
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.itsaky.androidide.buildinfo.BuildInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.debug.KillVmAction
import org.appdevforall.codeonthego.actions.debug.RestartVmAction
import org.appdevforall.codeonthego.actions.debug.StepIntoAction
import org.appdevforall.codeonthego.actions.debug.StepOutAction
import org.appdevforall.codeonthego.actions.debug.StepOverAction
import org.appdevforall.codeonthego.actions.debug.SuspendResumeVmAction
import org.appdevforall.codeonthego.activities.editor.BaseEditorActivity
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.targetcontrol.TargetConnections
import org.appdevforall.codeonthego.targetcontrol.TargetControlHostService
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.Experiments
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.slf4j.LoggerFactory

/**
 * @author Akash Yadav
 */
class DebuggerService : Service() {
	inner class Binder : android.os.Binder() {
		fun getService(): DebuggerService = this@DebuggerService
	}

	companion object {
		private val logger = LoggerFactory.getLogger(DebuggerService::class.java)
		const val EXTRA_DISPLAY_ID = "debugger.overlay.displayId"
	}

	private val actionsRegistry = ActionsRegistry.getInstance()
	private lateinit var actionsList: List<ActionItem>
	private var overlayManager: DebugOverlayManager? = null
	private val binder = Binder()
	private val serviceScope = CoroutineScope(Dispatchers.Default)

	internal var targetPackage: String? = null
	private var isAttached = false

	// Apps connect to the host service without creating it, so a debug session keeps it created.
	private var hostConnection: ServiceConnection? = null

	internal val hasOverlayManager: Boolean
		get() = overlayManager != null

	override fun onCreate() {
		logger.debug("onCreate()")
		super.onCreate()

		val context = this
		actionsList =
			mutableListOf<ActionItem>().apply {
				add(SuspendResumeVmAction(context))
				add(StepOverAction(context))
				add(StepIntoAction(context))
				add(StepOutAction(context))
				add(KillVmAction(context))
				add(RestartVmAction(context))
			}

		this.actionsList.forEach(actionsRegistry::registerAction)

		if (Experiments.isOn(Experiment.DIRECT_DEBUG)) {
			bindTargetControlHost()
		}

		serviceScope.launch {
			ForegroundAppReceiver.foregroundAppState
				.combine(
					IDEApplication.instance.foregroundActivityState,
				) { foregroundAppState, ourForegroundActivity -> foregroundAppState to ourForegroundActivity }
				.combine(ProcessLifecycleOwner.get().lifecycle.currentStateFlow) { (state, activity), process ->
					Triple(state, activity, process.isAtLeast(Lifecycle.State.STARTED))
				}.collectLatest { (foregroundAppState, ourForegroundActivity, cogoInFront) ->
					withContext(Dispatchers.Main) {
						onForegroundAppChanged(foregroundAppState, ourForegroundActivity, cogoInFront)
					}
				}
		}
	}

	private fun onForegroundAppChanged(
		foregroundAppState: ForegroundAppState,
		ourForegroundActivity: Activity? = IDEApplication.instance.foregroundActivity,
		cogoInFront: Boolean =
			ProcessLifecycleOwner
				.get()
				.lifecycle.currentState
				.isAtLeast(Lifecycle.State.STARTED),
	) {
		logger.debug("onForegroundAppChanged(event={})", foregroundAppState)
		setOverlayVisibility(
			shouldShowOverlay(
				foregroundAppState,
				ourForegroundActivity,
				cogoInFront,
				targetPackage,
				isAttached,
				directDebug = Experiments.isOn(Experiment.DIRECT_DEBUG),
			),
		)
	}

	private fun bindTargetControlHost() {
		val connection =
			object : ServiceConnection {
				override fun onServiceConnected(
					name: ComponentName?,
					service: IBinder?,
				) = Unit

				override fun onServiceDisconnected(name: ComponentName?) = Unit
			}
		// Left enabled after: an app binds only at startup, and the host accepts only the expected
		// app. CoGo disables it at startup when the experiment is off.
		TargetControlHostService.setServing(this, on = true)
		val intent =
			Intent()
				.setComponent(ComponentName(this, TargetControlHostService::class.java))
				.setAction(TargetControlHostService.ACTION_TARGET_CONTROL)
		if (bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
			hostConnection = connection
		} else {
			logger.error("Failed to bind the target control host")
			unbindService(connection)
		}
	}

	override fun onDestroy() {
		logger.debug("onDestroy()")
		targetPackage = null
		hostConnection?.let {
			hostConnection = null
			unbindService(it)
		}
		TargetConnections.INSTANCE.expect(null)
		serviceScope.cancelIfActive("DebuggerService is being destroyed")

		detachOverlay()
		overlayManager = null
		super.onDestroy()

		actionsList.forEach(actionsRegistry::unregisterAction)
	}

	fun showOverlay() {
		logger.debug("showOverlay()")
		this.overlayManager?.show()
	}

	fun hideOverlay() {
		logger.debug("hideOverlay()")
		this.overlayManager?.hide()
	}

	fun setOverlayVisibility(isShown: Boolean) = if (isShown) showOverlay() else hideOverlay()

	fun maybeMoveOverlayToDisplay(displayId: Int) {
		if (overlayManager?.attachedDisplayId == displayId) return

		hideOverlay()
		createOverlayManagerIfNeeded(displayId)
		showOverlay()
	}

	private fun createOverlayManagerIfNeeded(displayId: Int) {
		if (overlayManager?.attachedDisplayId != displayId) {
			hideOverlay()
			overlayManager = null
		}

		if (overlayManager == null) {
			overlayManager =
				DebugOverlayManager.create(
					ctx = this,
					displayId = displayId,
				)
		}
	}

	private fun detachOverlay() {
		try {
			hideOverlay()
		} catch (err: Throwable) {
			logger.error("Failed to hide debugger overlay", err)
		}
	}

	fun onConnectionStateUpdated(newState: DebuggerConnectionState) {
		isAttached = newState >= DebuggerConnectionState.ATTACHED
		setOverlayVisibility(isAttached)
		overlayManager?.refreshActions()
	}

	override fun onBind(intent: Intent?): IBinder {
		logger.debug("onBind(intent={}): extras={}", intent, intent?.extras)
		createOverlayManagerIfNeeded(displayId = intent?.extras?.getInt(EXTRA_DISPLAY_ID, -1) ?: -1)
		return this.binder
	}

	override fun onStartCommand(
		intent: Intent?,
		flags: Int,
		startId: Int,
	): Int {
		logger.debug(
			"onStartCommand(intent={}, flags={}, startId={}): extras={}",
			intent,
			flags,
			startId,
			intent?.extras,
		)
		// if the service is killed by the system, there is no point in restarting it
		return START_NOT_STICKY
	}
}

/**
 * Only the Shizuku server reports the foreground app. Without it (debugging without pairing,
 * ADFA-7162, [directDebug]) the state stays [ForegroundAppState.EMPTY], so the overlay shows for as
 * long as a VM is attached, except over a CoGo screen other than the editor. That includes over
 * other apps. [ourForegroundActivity] is the last resumed CoGo screen, kept while CoGo is in the
 * background, so [cogoInFront] decides whether that screen is actually showing.
 */
internal fun shouldShowOverlay(
	foregroundAppState: ForegroundAppState,
	ourForegroundActivity: Activity?,
	cogoInFront: Boolean,
	targetPackage: String?,
	isAttached: Boolean,
	directDebug: Boolean,
): Boolean {
	val isEditorActivityInForeground = ourForegroundActivity is BaseEditorActivity
	if (directDebug && foregroundAppState == ForegroundAppState.EMPTY) {
		return isAttached && (!cogoInFront || isEditorActivityInForeground)
	}
	val packageNames = foregroundAppState.packageNames
	val isCotg = BuildInfo.PACKAGE_NAME in packageNames
	return (isCotg && isEditorActivityInForeground) || (targetPackage != null && targetPackage in packageNames)
}
