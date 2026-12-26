package org.appdevforall.codeonthego.services.debug

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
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
import org.appdevforall.codeonthego.tasks.cancelIfActive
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

	@Volatile
	private var isAttached = false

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

		serviceScope.launch {
			IDEApplication.instance.foregroundActivityState
				.combine(ProcessLifecycleOwner.get().lifecycle.currentStateFlow) { activity, process ->
					activity to process.isAtLeast(Lifecycle.State.STARTED)
				}.collectLatest { (ourForegroundActivity, cogoInFront) ->
					withContext(Dispatchers.Main) {
						setOverlayVisibility(shouldShowOverlay(ourForegroundActivity, cogoInFront, isAttached))
					}
				}
		}
	}

	override fun onDestroy() {
		logger.debug("onDestroy()")
		targetPackage = null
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
		val cogoInFront =
			ProcessLifecycleOwner
				.get()
				.lifecycle.currentState
				.isAtLeast(Lifecycle.State.STARTED)
		setOverlayVisibility(shouldShowOverlay(IDEApplication.instance.foregroundActivityState.value, cogoInFront, isAttached))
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
 * Nothing tells CoGo which app is in front, so the overlay shows for as long as a VM is attached,
 * over any app, except over a CoGo screen other than the editor (ADFA-7162).
 * [ourForegroundActivity] is the last resumed CoGo screen, kept while CoGo is in the background, so
 * [cogoInFront] decides whether that screen is showing.
 */
internal fun shouldShowOverlay(
	ourForegroundActivity: Activity?,
	cogoInFront: Boolean,
	isAttached: Boolean,
): Boolean = isAttached && (!cogoInFront || ourForegroundActivity is BaseEditorActivity)
