package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.InternalException
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ReferenceType
import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.VirtualMachine
import com.sun.jdi.event.ClassPrepareEvent
import com.sun.jdi.request.EventRequest
import kotlinx.coroutines.CompletableDeferred
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Waits for classes of the debugged VM to be prepared, without stopping it.
 *
 * [await] comes from the client, [onPrepared] from the event thread and [close] when the VM is
 * gone. Each wait owns one `SUSPEND_NONE` class prepare request, deleted when the wait ends.
 */
internal class ClassPrepareWaits(
	private val vm: VirtualMachine,
) {
	private val waits = ConcurrentHashMap<EventRequest, CompletableDeferred<Boolean>>()

	@Volatile
	private var closed = false

	companion object {
		private val logger = LoggerFactory.getLogger(ClassPrepareWaits::class.java)
	}

	/**
	 * Returns true once [className] is prepared, or false if the VM goes away first. Blocks on
	 * JDWP: call it off the main thread.
	 */
	suspend fun await(className: String): Boolean =
		try {
			awaitPrepared(className)
		} catch (e: InternalException) {
			// A JDWP failure that is not a disconnect: the VM is no use to wait on, and the caller
			// is a keep-alive that must not take CoGo down with it.
			logger.warn("Class prepare wait for '{}' failed", className, e)
			false
		} catch (e: ObjectCollectedException) {
			logger.warn("Class prepare wait for '{}' failed", className, e)
			false
		}

	private suspend fun awaitPrepared(className: String): Boolean {
		val done = CompletableDeferred<Boolean>()
		val manager =
			try {
				vm.eventRequestManager()
			} catch (e: VMDisconnectedException) {
				return false
			}
		val request =
			try {
				manager.createClassPrepareRequest().apply {
					addClassFilter(className)
					setSuspendPolicy(EventRequest.SUSPEND_NONE)
				}
			} catch (e: VMDisconnectedException) {
				return false
			}
		waits[request] = done
		try {
			if (closed) {
				return false
			}
			request.enable()
			// Prepared before the request was enabled: no event will come.
			if (vm.classesByName(className).any(ReferenceType::isPrepared)) {
				return true
			}
			return done.await()
		} catch (e: VMDisconnectedException) {
			return false
		} finally {
			waits.remove(request)
			try {
				manager.deleteEventRequest(request)
			} catch (e: VMDisconnectedException) {
				logger.debug("VM disconnected before a class prepare request was deleted", e)
			}
		}
	}

	/** Returns true if [event] answers a wait, and so belongs to no breakpoint spec. */
	fun onPrepared(event: ClassPrepareEvent): Boolean = waits[event.request()]?.complete(true) != null

	/** Ends every wait, and any later one, with false. */
	fun close() {
		closed = true
		waits.values.forEach { it.complete(false) }
	}
}
