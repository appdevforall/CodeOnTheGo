package org.appdevforall.codeonthego.targetcontrol

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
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
 * The service is exported, so the checks in [HostBinder] are the whole trust boundary.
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
		) {
			val uid = callingUid()
			val rejection =
				TargetCallerGate.rejectionFor(uid, packageName, packagesForUid(uid), connections.expectedPackage)
			if (rejection != null || packageName == null || target == null) {
				val error = SecurityException("Rejected connect: ${rejection ?: "uid $uid sent no control interface"}")
				log.warn("Target control host rejected a connect", error)
				throw error
			}

			val appVersion = target.interfaceVersion()
			if (!TargetCallerGate.isSupportedVersion(appVersion)) {
				log.warn(
					"{} has target runtime interface {}, this CoGo speaks {}",
					packageName,
					appVersion,
					ITargetControl.INTERFACE_VERSION,
				)
				// TODO(ADFA-7162): the launch path shows "Rebuild to debug or profile" with both versions.
				// Published only if still expected; refused either way.
				connections.onVersionMismatch(
					TargetConnectionState.VersionMismatch(packageName, appVersion, ITargetControl.INTERFACE_VERSION),
				)
				throw SecurityException("Unsupported target runtime interface $appVersion")
			}

			val binder = target.asBinder()
			if (binder != null) {
				try {
					binder.linkToDeath({ connections.onBinderDied(binder) }, 0)
				} catch (e: Exception) {
					log.warn("{} died before its connect completed", packageName, e)
					return
				}
			}
			// The gate read the expected package before the calls into the app above; CoGo may have
			// stopped expecting it since.
			if (!connections.onConnected(TargetConnectionState.Connected(packageName, uid, target, foreground = false), binder)) {
				val error = SecurityException("Rejected connect: $packageName is no longer expected")
				log.warn("Target control host rejected a connect", error)
				throw error
			}
			log.info("{} connected over the target control channel", packageName)
		}

		override fun onForegroundChanged(foreground: Boolean) {
			val uid = callingUid()
			if (!connections.onForegroundChanged(uid, foreground)) {
				log.warn("Ignored a foreground report from uid {}, which is not the connected app", uid)
			}
		}
	}

	companion object {
		private val log = LoggerFactory.getLogger(TargetControlHostService::class.java)

		/** Matches the manifest intent-filter and the runtime's bind intent (HostClient). */
		const val ACTION_TARGET_CONTROL = "org.appdevforall.codeonthego.TARGET_CONTROL_ACTION"
	}
}
