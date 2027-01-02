package org.appdevforall.codeonthego.lsp.java.debug

import androidx.annotation.VisibleForTesting
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.spi.Connection
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.Socket
import java.util.Timer
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.schedule
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Serves the connections to the debugger's port, which any app on the phone can open. Each one is
 * served on a thread of its own, so one that says nothing keeps nobody out, and it is closed after
 * [limit] unless it turned out to be the app to debug (ADFA-7720). JDI makes one VM at a time, so one
 * that greets like an app and stops then can still hold up another until it is cut off.
 *
 * @param createVm makes a VM of a connection after the greeting. Blocks until the other side answers.
 * @param onConnect gets the VM, its start codes, and a function to call before the VM is attached: true
 *   means that the connection stays open from then on, false that it was cut off already.
 * @param onSilent is told the port of a stranger that was cut off because it stopped answering.
 * @param onCommand is called for each command that goes to the accepted VM.
 */
internal class JDWPListenerThread(
	private val listener: ListenerState,
	private val createVm: (Connection) -> VirtualMachine,
	private val onConnect: (vm: VirtualMachine, codes: Set<Long>, accepted: () -> Boolean) -> Unit,
	private val onSilent: (port: Int) -> Unit,
	private val onCommand: () -> Unit = {},
	private val limit: Duration = SILENCE_LIMIT,
) : Thread("JDWPListenerThread") {
	private val watch = Timer("JDWPSilenceWatch", true)

	// So that an app that floods the port can't use up CoGo's threads.
	private val slots = Semaphore(MAX_UNPROVEN)

	override fun run() {
		while (!isInterrupted) {
			val socket =
				try {
					logger.debug("Waiting for VM connection")
					listener.accept()
				} catch (e: IOException) {
					if (!listener.isListening) break
					logger.error("An error occurred while listening for VM connections", e)
					continue
				}
			if (!slots.tryAcquire()) {
				logger.warn("Too many connections; closed the one from port {}", socket.port)
				close(socket)
				continue
			}
			thread(name = "JDWPConnection-${socket.port}", isDaemon = true) {
				try {
					serve(socket)
				} finally {
					slots.release()
				}
			}
		}
		logger.debug("The listener has ended")
	}

	private fun serve(socket: Socket) {
		val silent = AtomicBoolean()
		// Closing the connection is what ends a call that waits for a silent peer.
		val cutOff =
			watch.schedule(limit.inWholeMilliseconds) {
				silent.set(true)
				close(socket)
			}
		val accepted = AtomicBoolean()
		try {
			val connection = JdwpConnection(socket, accepted::get) { if (accepted.get()) onCommand() }
			connection.handshake()
			val vm = createVm(connection)
			onConnect(vm, StartGateRelease.codes(vm)) { cutOff.cancel().also(accepted::set) }
		} catch (e: Throwable) {
			logger.warn("The connection from port {} is not an app to debug, or failed", socket.port, e)
		} finally {
			cutOff.cancel()
			if (!accepted.get()) close(socket)
			if (silent.get()) {
				logger.warn("Cut off the connection from port {}: it stayed silent for {}", socket.port, limit)
				onSilent(socket.port)
			}
		}
	}

	// An exception would end the timer or this listener, and with it the port for every later app.
	private fun close(socket: Socket) {
		try {
			socket.close()
		} catch (e: IOException) {
			logger.warn("Closing the connection from port {} failed", socket.port, e)
		}
	}

	companion object {
		private val logger = LoggerFactory.getLogger(JDWPListenerThread::class.java)

		/** How many connections are served at a time before one proves to be the app to debug. */
		@VisibleForTesting
		const val MAX_UNPROVEN = 32

		// The app greets within milliseconds, and nobody waits for a silent stranger. So generous, for a
		// phone that is short of memory.
		private val SILENCE_LIMIT = 10.seconds
	}
}
