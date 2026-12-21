package org.appdevforall.codeonthego.targetcontrol

import org.appdevforall.codeonthego.targetruntime.ITargetControl

/**
 * The trust rules of the control channel, kept free of Android calls so they are JVM-testable.
 */
internal object TargetCallerGate {
	/**
	 * Whether a `connect` may proceed.
	 *
	 * @param callingUid the Binder caller, for the rejection message
	 * @param claimedPackage the package the caller says it is
	 * @param packagesForUid what PackageManager reports for [callingUid]; null when the uid is unknown
	 * @return null when accepted, else the reason for the rejection. Whether CoGo expects the app
	 *   is not checked here: [TargetConnections] registers it either way and acts only on the
	 *   expected one.
	 */
	fun rejectionFor(
		callingUid: Int,
		claimedPackage: String?,
		packagesForUid: Array<String>?,
	): String? =
		when {
			claimedPackage.isNullOrEmpty() -> {
				"uid $callingUid named no package"
			}

			packagesForUid == null || claimedPackage !in packagesForUid -> {
				"uid $callingUid does not own $claimedPackage"
			}

			else -> {
				null
			}
		}

	/** True when the app's runtime speaks the interface revision this CoGo was built with. */
	fun isSupportedVersion(appVersion: Int): Boolean = appVersion == ITargetControl.INTERFACE_VERSION
}
