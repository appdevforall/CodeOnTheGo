package org.appdevforall.codeonthego.targetcontrol

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import org.appdevforall.codeonthego.targetruntime.ITargetControl
import org.appdevforall.codeonthego.targetruntime.ITargetControlHost
import org.slf4j.LoggerFactory

/**
 * CoGo side of the control channel that replaces Shizuku (ADFA-7720). An app built with CoGo binds
 * it when its main process starts and registers its [ITargetControl].
 *
 * The app binds without BIND_AUTO_CREATE, so it only connects while CoGo keeps this service
 * created. A debug or profile session does that by binding it itself (Phase 2, ADFA-7162).
 *
 * The service is exported, so the checks in [HostBinder] are the whole trust boundary. The
 * manifest declares it disabled: the experiment that uses it enables it ([setServing]), and CoGo
 * disables it again at startup with the experiment off, so a CoGo without the experiment serves no
 * binding at all.
 */
class TargetControlHostService : Service() {
	// A connected app holds this binder past onDestroy, so it must not reach the service: take
	// the application's PackageManager, not this service's.
	private val binder by lazy {
		val packageManager = applicationContext.packageManager
		HostBinder(TargetConnections.INSTANCE, packagesForUid = { uid -> packageManager.getPackagesForUid(uid) })
	}

	override fun onBind(intent: Intent?): IBinder? {
		if (intent?.action != ACTION_TARGET_CONTROL) {
			log.debug("Rejecting bind request: action={}", intent?.action)
			return null
		}
		return binder
	}

	/**
	 * The AIDL surface apps call.
	 *
	 * @property packagesForUid PackageManager.getPackagesForUid, injected for JVM tests
	 * @property callingUid Binder.getCallingUid, injected for JVM tests
	 */
	internal class HostBinder(
		private val connections: TargetConnections,
		private val packagesForUid: (Int) -> Array<String>?,
		private val callingUid: () -> Int = Binder::getCallingUid,
	) : ITargetControlHost.Stub() {
		override fun connect(
			packageName: String?,
			target: ITargetControl?,
			interfaceVersion: Int,
		) {
			val uid = callingUid()
			val rejection = TargetCallerGate.rejectionFor(uid, packageName, packagesForUid(uid))
			if (rejection != null || packageName == null || target == null) {
				val error = SecurityException("Rejected connect: ${rejection ?: "uid $uid sent no control interface"}")
				log.warn("Target control host rejected a connect", error)
				throw error
			}

			// Never call into target here: it is the caller's binder, and a call that does not
			// return would hold one of CoGo's Binder threads.
			val appVersion = interfaceVersion
			val binder = target.asBinder()
			var recipient: IBinder.DeathRecipient? = null
			if (binder != null) {
				val r = IBinder.DeathRecipient { connections.onBinderDied(packageName, binder) }
				try {
					binder.linkToDeath(r, 0)
				} catch (e: RemoteException) {
					log.info("{} died before its connect completed", packageName)
					return
				}
				recipient = r
			}
			// register refuses a binder that died after linkToDeath, whose death notice found
			// nothing to clear.
			when (connections.register(packageName, uid, target, binder, recipient, appVersion)) {
				TargetConnections.Registered.YES -> Unit

				TargetConnections.Registered.DEAD -> {
					log.info("{} died before its connect completed", packageName)
					return
				}

				// The runtime logs the refusal and runs on without the channel.
				TargetConnections.Registered.NOT_EXPECTED -> {
					log.debug("Refused {}: CoGo expects {}", packageName, connections.expectedPackage)
					throw SecurityException("$packageName is not the app CoGo expects")
				}
			}

			// An app refused for its version stays registered on purpose: ADFA-7162 builds the
			// version-mismatch message from that registration, until the app's binder dies.
			if (!TargetCallerGate.isSupportedVersion(appVersion)) {
				log.warn(
					"{} has target runtime interface {}, this CoGo speaks {}",
					packageName,
					appVersion,
					ITargetControl.INTERFACE_VERSION,
				)
				// TODO(ADFA-7162): the launch path shows "Rebuild to debug or profile" with both versions.
				throw SecurityException("Unsupported target runtime interface $appVersion")
			}
			log.info("{} registered on the target control channel", packageName)
		}

		override fun onForegroundChanged(foreground: Boolean) {
			val uid = callingUid()
			if (!connections.onForegroundChanged(uid, foreground)) {
				// Any app can send this oneway call, so not a warning.
				log.debug("Ignored a foreground report from uid {}, which registered no app", uid)
			}
		}
	}

	companion object {
		private val log = LoggerFactory.getLogger(TargetControlHostService::class.java)

		/** Matches the manifest intent-filter and the runtime's bind intent (HostClient). */
		const val ACTION_TARGET_CONTROL = "org.appdevforall.codeonthego.TARGET_CONTROL_ACTION"

		/**
		 * Enables the service, or returns it to its manifest state, disabled. While disabled no app
		 * can bind it, nor start CoGo's process by binding it.
		 */
		fun setServing(
			context: Context,
			on: Boolean,
		) {
			val packageManager = context.packageManager
			val component = ComponentName(context, TargetControlHostService::class.java)
			val wanted =
				if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
			if (packageManager.getComponentEnabledSetting(component) == wanted) return
			log.info("Target control host {}", if (on) "enabled" else "disabled")
			packageManager.setComponentEnabledSetting(component, wanted, PackageManager.DONT_KILL_APP)
		}
	}
}
