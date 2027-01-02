package org.appdevforall.codeonthego.lsp.java.debug

import org.slf4j.LoggerFactory

/**
 * Options for the Java debugger.
 *
 * @author Akash Yadav
 */
object JdwpOptions {
	private val logger = LoggerFactory.getLogger(JdwpOptions::class.java)

	/**
	 * Whether the debugger is enabled or not.
	 */
	const val JDWP_ENABLED = true

	/**
	 * The port at which the debug adapter is currently listening for
	 * JDWP connections.
	 */
	fun activeJdwpPort(): Int {
		val messagePrefix = "Cannot get current JDWP port."
		val debugAdapter =
			JavaDebugAdapter.currentInstance()
				?: run {
					logger.error("{} No debug adapter instance found.", messagePrefix)
					return -1
				}

		val port =
			debugAdapter.listenerState.port
				?: run {
					logger.error("{} Debug adapter is not listening for connections.", messagePrefix)
					return -1
				}

		return port
	}
}
