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
 * The one record of the apps registered over the control channel, and of the app CoGo expects.
 *
 * Every app whose uid owns its package is registered, expected or not, so an app that started
 * before CoGo expected it connects as soon as it is expected, without restarting. [state] shows
 * only the expected app's registration; the others are kept, never acted on.
 *
 * The direct debug launch (ADFA-7162) sets [expect], and the debugger service clears it, behind the
 * ADFA-7723 experiment; the overlay (ADFA-7721) and the profiler (ADFA-7722) will too.
 */
class TargetConnections internal constructor() {
	private class Registration(
		val uid: Int,
		val control: ITargetControl,
		val binder: IBinder?,
		val recipient: IBinder.DeathRecipient?,
		val appVersion: Int,
		var foreground: Boolean = false,
	)

	private val mutableState = MutableStateFlow<TargetConnectionState>(TargetConnectionState.Disconnected)

	/** The expected app's connection; observe it rather than polling. */
	val state: StateFlow<TargetConnectionState> = mutableState.asStateFlow()

	/** The applicationId CoGo acts on; null acts on none. */
	@Volatile
	var expectedPackage: String? = null
		private set

	// By package. An app restarts under a new binder, which replaces its old registration.
	private val registrations = HashMap<String, Registration>()

	/**
	 * Sets the app CoGo acts on, for the open project's selected variant. [state] switches to its
	 * registration at once if it has one, else to Disconnected.
	 */
	@Synchronized
	fun expect(applicationId: String?) {
		expectedPackage = applicationId
		publish()
	}

	/**
	 * Registers [control], whose uid the caller has checked. Returns false, registering nothing,
	 * when [binder] is already dead: its death notice may have run before this call, and would then
	 * never clear the registration. [recipient] is unlinked when the registration is replaced or the
	 * binder dies.
	 */
	@Synchronized
	internal fun register(
		packageName: String,
		uid: Int,
		control: ITargetControl,
		binder: IBinder?,
		recipient: IBinder.DeathRecipient?,
		appVersion: Int,
	): Boolean {
		if (binder != null && !binder.isBinderAlive) {
			unlink(binder, recipient)
			return false
		}
		registrations.put(packageName, Registration(uid, control, binder, recipient, appVersion))?.let {
			unlink(it.binder, it.recipient)
		}
		publish()
		return true
	}

	@Synchronized
	internal fun onBinderDied(
		packageName: String,
		binder: IBinder,
	) {
		// Identity: the death of an older process must not clear its successor.
		val current = registrations[packageName] ?: return
		if (current.binder !== binder) return
		registrations.remove(packageName)
		unlink(binder, current.recipient)
		publish()
	}

	/** Records a foreground report from [callingUid]; false when no app of that uid is registered. */
	@Synchronized
	internal fun onForegroundChanged(
		callingUid: Int,
		foreground: Boolean,
	): Boolean {
		var found = false
		for (registration in registrations.values) {
			if (registration.uid == callingUid) {
				registration.foreground = foreground
				found = true
			}
		}
		if (found) publish()
		return found
	}

	private fun publish() {
		val packageName = expectedPackage
		val registration = packageName?.let { registrations[it] }
		mutableState.value =
			when {
				packageName == null || registration == null -> {
					TargetConnectionState.Disconnected
				}

				!TargetCallerGate.isSupportedVersion(registration.appVersion) -> {
					TargetConnectionState.VersionMismatch(packageName, registration.appVersion, ITargetControl.INTERFACE_VERSION)
				}

				else -> {
					TargetConnectionState.Connected(packageName, registration.uid, registration.control, registration.foreground)
				}
			}
	}

	private fun unlink(
		binder: IBinder?,
		recipient: IBinder.DeathRecipient?,
	) {
		if (binder == null || recipient == null) return
		runCatching { binder.unlinkToDeath(recipient, 0) }
	}

	companion object {
		/** The process-wide registry the host service publishes into. */
		@JvmStatic
		val INSTANCE = TargetConnections()
	}
}
