package org.appdevforall.codeonthego.targetcontrol

/**
 * The provider calls CoGo makes on an app's target runtime (ADFA-7162). The runtime side declares
 * the same values in `TargetRuntimeInstaller`; CoGo cannot depend on that module, whose manifest
 * must never merge into CoGo's, so `TargetRuntimeContractTest` keeps the two in step.
 */
object TargetRuntimeContract {
	/** The runtime's provider authority in the app [applicationId]. */
	fun authority(applicationId: String): String = "$applicationId.cotg-target-runtime"

	/**
	 * Writes the JDWP marker for the next start of the main process. The call's `arg` is CoGo's
	 * listen port as a decimal string; the reply holds [KEY_ARMED].
	 */
	const val METHOD_ARM_JDWP = "armJdwp"

	/** Ends the app's process; the caller sees a DeadObjectException. */
	const val METHOD_EXIT_PROCESS = "exitProcess"

	/** Replies with [KEY_PID] while the process is alive. */
	const val METHOD_PING = "ping"

	/** Boolean: whether the marker was written. False means a bad port or an unwritable file. */
	const val KEY_ARMED = "armed"

	/** Int: the replying process's pid. */
	const val KEY_PID = "pid"
}
