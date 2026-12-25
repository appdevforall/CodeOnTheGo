package org.appdevforall.codeonthego.lsp.java.debug

import androidx.annotation.WorkerThread
import com.sun.jdi.VirtualMachine
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.java.debug.spec.EventRequestSpecList
import org.appdevforall.codeonthego.lsp.java.debug.utils.EvaluationContext

/**
 * Represents a connected VM state.
 *
 * @property client The client model for the VM, containing basic metadata.
 * @property vm The connected VM.
 * @property eventHandler The event handler for the VM, if it supports events.
 */
internal data class VmConnection(
	val client: RemoteClient,
	val vm: VirtualMachine,
	val threadState: ThreadState = ThreadState(vm),
	val eventHandler: EventHandler? = null,
	val evalContext: EvaluationContext = EvaluationContext(),
) : AutoCloseable {
	/** Where the VM is paused, or `null` while it runs. Kept for a debug client that takes it over. */
	@Volatile
	var stop: DebugStop? = null

	val isHandlingEvents: Boolean
		get() = eventHandler != null

	/**
	 * The event request spec list for the VM.
	 */
	val eventRequestSpecList: EventRequestSpecList?
		get() = eventHandler?.eventRequestSpecList

	/**
	 * Start listening for events from the VM.
	 */
	fun startEventHandler() {
		eventHandler?.startListening()
	}

	@WorkerThread
	override fun close() {
		eventHandler?.close()
		vm.dispose()
		evalContext.close()
	}
}
