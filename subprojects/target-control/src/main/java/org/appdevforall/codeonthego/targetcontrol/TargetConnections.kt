package org.appdevforall.codeonthego.targetcontrol

import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.appdevforall.codeonthego.targetruntime.ITargetControl

/** What CoGo knows of the app it debugs or profiles. */
sealed interface TargetConnectionState {
	/** No app is connected. */
	data object Disconnected : TargetConnectionState

	/**
	 * The expected app connected with a supported runtime.
	 *
	 * @property foreground the app's last foreground report; false until it sends one
	 */
	data class Connected(
		val packageName: String,
		val uid: Int,
		val control: ITargetControl,
		val foreground: Boolean,
	) : TargetConnectionState

	/**
	 * The expected app connected, but its runtime speaks another interface revision. The app needs
	 * a rebuild with this CoGo.
	 */
	data class VersionMismatch(
		val packageName: String,
		val appVersion: Int,
		val ideVersion: Int,
	) : TargetConnectionState
}

/**
 * The one record of the app connected over the control channel, and of the app CoGo expects.
 *
 * The direct debug launch (ADFA-7162) sets [expect], and the debugger service clears it, behind the
 * ADFA-7723 experiment; the overlay (ADFA-7721) and the profiler (ADFA-7722) will too. Until one
 * does, every connect is refused.
 */
class TargetConnections internal constructor() {
	private val mutableState = MutableStateFlow<TargetConnectionState>(TargetConnectionState.Disconnected)

	/** The current connection; observe it rather than polling. */
	val state: StateFlow<TargetConnectionState> = mutableState.asStateFlow()

	/** The applicationId CoGo will accept a connect from; null accepts none. */
	@Volatile
	var expectedPackage: String? = null
		private set

	/** The binder of the connected app, so a death from an older process cannot clear a newer one. */
	private var connectedBinder: IBinder? = null

	/**
	 * Sets the app CoGo will accept, for the open project's selected variant. Passing another
	 * package, or null, drops the current connection.
	 */
	@Synchronized
	fun expect(applicationId: String?) {
		if (applicationId != expectedPackage) {
			connectedBinder = null
			mutableState.value = TargetConnectionState.Disconnected
		}
		expectedPackage = applicationId
	}

	/**
	 * Publishes [state] unless CoGo stopped expecting its app while the connect ran. Returns
	 * whether it did.
	 */
	@Synchronized
	internal fun onConnected(
		state: TargetConnectionState.Connected,
		binder: IBinder?,
	): Boolean {
		if (state.packageName != expectedPackage) return false
		connectedBinder = binder
		mutableState.value = state
		return true
	}

	/** As [onConnected]. */
	@Synchronized
	internal fun onVersionMismatch(state: TargetConnectionState.VersionMismatch): Boolean {
		if (state.packageName != expectedPackage) return false
		connectedBinder = null
		mutableState.value = state
		return true
	}

	@Synchronized
	internal fun onBinderDied(binder: IBinder) {
		if (binder === connectedBinder) {
			connectedBinder = null
			mutableState.value = TargetConnectionState.Disconnected
		}
	}

	/** Records a foreground report, but only from the uid that connected. */
	@Synchronized
	internal fun onForegroundChanged(
		callingUid: Int,
		foreground: Boolean,
	): Boolean {
		val current = mutableState.value as? TargetConnectionState.Connected ?: return false
		if (current.uid != callingUid) {
			return false
		}
		mutableState.value = current.copy(foreground = foreground)
		return true
	}

	companion object {
		/** The process-wide registry the host service publishes into. */
		@JvmStatic
		val INSTANCE = TargetConnections()
	}
}
