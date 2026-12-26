package org.appdevforall.codeonthego.lsp.java.debug

import android.net.TrafficStats
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.Connector
import com.sun.tools.jdi.SocketListeningConnector
import com.sun.tools.jdi.isListening
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import java.util.concurrent.atomic.AtomicBoolean

internal data class ListenerState(
	// Replaced when a recreated editor connects a new client, so the port the app was armed with stays open.
	@Volatile var client: IDebugClient,
	val connector: SocketListeningConnector,
	val args: Map<String, Connector.Argument>,
) {
	private val invalidated = AtomicBoolean(false)

	private companion object {
		// Tag used to identify the JDWP listener socket for traffic-stats accounting.
		// Bytes spell "JDWL" (J=0x4A, D=0x44, W=0x57, L=0x4C).
		private const val JDWP_LISTENER_SOCKET_TAG = 0x4A44574C
	}

	/**
	 * Whether we're currently listening for incoming connections.
	 */
	val isListening: Boolean
		get() = connector.isListening(args)

	/**
	 * Whether this listener state has been invalidated.
	 */
	val isInvalidated: Boolean
		get() = invalidated.get()

	/**
	 * The address we're listening at. May be `null` when we're not listening.
	 */
	var listenAddress: String? = null
		private set
		get() = field.takeIf { isListening }

	/**
	 * Start listening for connections from VMs.
	 *
	 * @return The address of the listening socket.
	 */
	fun startListening(): String {
		val previousTag = TrafficStats.getThreadStatsTag()
		TrafficStats.setThreadStatsTag(JDWP_LISTENER_SOCKET_TAG)
		val address =
			try {
				connector.startListening(args)
			} finally {
				TrafficStats.setThreadStatsTag(previousTag)
			}
		listenAddress = address
		return address
	}

	/**
	 * Invalidate this listener state.
	 */
	fun invalidate() {
		if (isListening) {
			stopListening()
		}

		invalidated.set(true)
	}

	/**
	 * Stop listening for connections from VMs.
	 */
	fun stopListening() {
		try {
			connector.stopListening(args)
		} finally {
			invalidated.set(true)
			listenAddress = null
		}
	}

	/**
	 * Accept a connection from a VM.
	 *
	 * @return The connected VM.
	 */
	fun accept(): VirtualMachine = connector.accept(args)
}
