package org.appdevforall.codeonthego.lsp.debug

/**
 * Metadata about the remove client being debugged.
 *
 * @property name The name of the client.
 * @property version The version of the client.
 * @property capabilities The capabilities of the client.
 * @property adapter The debug adapter to which this client is connected to.
 *
 * @author Akash Yadav
 */
data class RemoteClient(
	val name: String,
	val version: String,
	val capabilities: RemoteClientCapabilities,
	val adapter: IDebugAdapter,
) {
	// Two sessions of one app have equal values, and one must not pass for the other.
	override fun equals(other: Any?) = this === other

	override fun hashCode() = System.identityHashCode(this)
}

/**
 * Capabilities of the remote client.
 *
 * @property breakpointSupport Whether the remote client supports setting/unsetting breakpoints.
 * @property stepSupport Whether the remote client can step through code execution.
 * @property threadInfoSupport Whether the remote client supports getting thread information.
 * @property threadListSupport Whether the remote client supports getting a list of threads.
 * @property suspensionSupport Whether the remote client supports suspending and resuming execution.
 * @property killSupport Whether the remote client supports killing the debug application process.
 */
data class RemoteClientCapabilities(
	val breakpointSupport: Boolean,
	val stepSupport: Boolean,
	val threadInfoSupport: Boolean,
	val threadListSupport: Boolean,
	val suspensionSupport: Boolean,
	val killSupport: Boolean,
)
