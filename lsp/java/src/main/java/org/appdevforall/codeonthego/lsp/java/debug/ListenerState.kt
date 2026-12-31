package org.appdevforall.codeonthego.lsp.java.debug

import android.net.TrafficStats
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** The debugger's port, on which the debugged app connects to CoGo. */
internal class ListenerState(
	// Replaced when a recreated editor connects a new client, so the port the app was told stays open.
	@Volatile var client: IDebugClient,
) {
	@Volatile
	private var server: ServerSocket? = null

	val isListening: Boolean
		get() = server?.isClosed == false

	/** The port, null while not listening. */
	val port: Int?
		get() = server?.takeUnless { it.isClosed }?.localPort

	/** Opens the port. Blocks. */
	fun startListening() {
		val previousTag = TrafficStats.getThreadStatsTag()
		TrafficStats.setThreadStatsTag(JDWP_LISTENER_SOCKET_TAG)
		try {
			server = openLoopback()
		} finally {
			TrafficStats.setThreadStatsTag(previousTag)
		}
	}

	/** Waits for the next connection. Throws once the port is closed. */
	fun accept(): Socket = checkNotNull(server) { "Not listening" }.accept()

	fun close() {
		server?.close()
	}

	companion object {
		// Tag used to identify the JDWP listener socket for traffic-stats accounting.
		// Bytes spell "JDWL" (J=0x4A, D=0x44, W=0x57, L=0x4C).
		private const val JDWP_LISTENER_SOCKET_TAG = 0x4A44574C

		private const val BACKLOG = 16

		/**
		 * A free port on 127.0.0.1 only. JDWP has no authentication, so a port that can be reached from
		 * the network would hand any host control of the app. IPv4, as the target runtime connects to it.
		 */
		fun openLoopback() = ServerSocket(0, BACKLOG, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
	}
}
