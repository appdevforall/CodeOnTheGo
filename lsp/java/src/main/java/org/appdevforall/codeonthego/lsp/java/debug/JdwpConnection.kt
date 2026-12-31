package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.connect.spi.ClosedConnectionException
import com.sun.jdi.connect.spi.Connection
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket

/**
 * One JDWP connection, for JDI. Another thread may [close] it, which ends a read or write that hangs.
 *
 * @param accepted whether the other side has proved to be the app to debug. Until then it may send only
 *   small packets, or a few strangers could use up CoGo's memory.
 * @param onCommand is called for each command that is sent.
 */
internal class JdwpConnection(
	private val socket: Socket,
	private val accepted: () -> Boolean = { true },
	private val onCommand: () -> Unit = {},
) : Connection() {
	private val input = DataInputStream(socket.getInputStream().buffered())
	private val output = socket.getOutputStream()
	private val writeLock = Any()

	init {
		socket.tcpNoDelay = true
	}

	/** Exchanges the greeting that starts JDWP. Waits as long as the other side takes. */
	fun handshake() {
		output.write(GREETING)
		val answer = ByteArray(GREETING.size).also(input::readFully)
		if (!answer.contentEquals(GREETING)) throw IOException("The other side does not speak JDWP")
	}

	/** The next packet, its length included; empty when the other side has closed the connection. */
	override fun readPacket(): ByteArray {
		orClosed {
			synchronized(input) {
				val length =
					try {
						input.readInt()
					} catch (e: EOFException) {
						return ByteArray(0)
					}
				val largest = if (accepted()) MAX_PACKET_SIZE else MAX_UNPROVEN_PACKET_SIZE
				if (length !in HEADER_SIZE..largest) throw IOException("Not a JDWP packet: $length bytes")
				val packet =
					try {
						ByteArray(length)
					} catch (e: OutOfMemoryError) {
						// Costs the debugged app its connection, not CoGo its process.
						throw IOException("No memory for a packet of $length bytes", e)
					}
				repeat(Int.SIZE_BYTES) { packet[it] = (length ushr (24 - 8 * it)).toByte() }
				input.readFully(packet, Int.SIZE_BYTES, length - Int.SIZE_BYTES)
				return packet
			}
		}
	}

	override fun writePacket(packet: ByteArray) {
		onCommand()
		orClosed { synchronized(writeLock) { output.write(packet) } }
	}

	override fun close() = socket.close()

	override fun isOpen() = !socket.isClosed

	// JDI tells a connection that this side closed from one that failed.
	private inline fun <T> orClosed(io: () -> T): T {
		if (!isOpen) throw ClosedConnectionException()
		try {
			return io()
		} catch (e: IOException) {
			throw if (isOpen) e else ClosedConnectionException()
		}
	}

	private companion object {
		val GREETING = "JDWP-Handshake".toByteArray(Charsets.US_ASCII)
		const val HEADER_SIZE = 11

		// The largest reply seen, a list of all classes, had 2.1 MB. The length comes from the other side.
		const val MAX_PACKET_SIZE = 64 * 1024 * 1024

		// Up to the start code, the app sends a few hundred bytes at a time.
		const val MAX_UNPROVEN_PACKET_SIZE = 1024 * 1024
	}
}
