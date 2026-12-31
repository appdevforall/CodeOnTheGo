package org.appdevforall.codeonthego.lsp.debug

import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointResponse
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListResponse

/**
 * A debug adapter provides support for debugging a given type of file.
 *
 * @author Akash Yadav
 */
interface IDebugAdapter {
	/**
	 * Whether the debug adapter is ready for a debug session.
	 */
	val isReady: Boolean

	/**
	 * Connect the debug adapter to the given client.
	 *
	 * @param client The client to connect to.
	 */
	suspend fun connectDebugClient(client: IDebugClient): DebugClientConnectionResult

	/**
	 * Get the remote clients connected to this debug adapter.
	 *
	 * @return The set of remote clients.
	 */
	suspend fun connectedRemoteClients(): Set<RemoteClient>

	/**
	 * Suspend the execution of the given client. Has no effect if the VM is already suspended.
	 *
	 * @param client The client to suspend.
	 * @return `true` if the client was suspended, `false` otherwise.
	 */
	suspend fun suspendClient(client: RemoteClient): Boolean

	/**
	 * Resume the execution of the given client. Has no effect if the VM is not suspended.
	 *
	 * @param client The client to resume.
	 * @return `true` if the client was resumed, `false` otherwise.
	 */
	suspend fun resumeClient(client: RemoteClient): Boolean

	/**
	 * Kill the client process. This may be called when the user wants to stop or restart the
	 * debug session.
	 *
	 * @param client The client to kill.
	 * @return `true` if the client was killed, `false` otherwise.
	 */
	suspend fun killClient(client: RemoteClient): Boolean

	/**
	 * Set breakpoints in source code.
	 *
	 * @param request The request definition of the breakpoints to set.
	 * @return The response definition of the breakpoints set.
	 */
	suspend fun setBreakpoints(request: BreakpointRequest): BreakpointResponse

	/**
	 * Let the app of [client] go on past its start gate, where the target runtime holds it after the
	 * debugger attaches so the client can set its breakpoints before `Application.onCreate` runs
	 * (ADFA-7162). The client calls this once those are set, or have failed. Releasing a VM that
	 * holds no gate does nothing.
	 *
	 * Not suspending, so it can run where the caller has been cancelled.
	 *
	 * @param client The client whose app to release.
	 */
	fun releaseStart(client: RemoteClient) {}

	/**
	 * Let only the threads go on by which the app of [client] receives messages from the IDE, so that a
	 * paused app can be asked to exit and none of its own code runs meanwhile (ADFA-7720). For an app
	 * that is about to end: its breakpoints are off from then on. Blocks on JDWP: call it off the main
	 * thread.
	 */
	fun wakeForMessages(client: RemoteClient) {}

	/**
	 * End the app of [client], if it is still connected, and wait until another VM can attach. Its
	 * threads stay where they are, so a paused app runs none of its own code. Blocks: call it off the
	 * main thread.
	 */
	fun endClient(client: RemoteClient) {}

	/**
	 * Detach from the VM of [client] and let it run, without ending it. Blocks on JDWP: call it off
	 * the main thread.
	 */
	fun disposeClient(client: RemoteClient) {}

	/**
	 * Step through a suspended program.
	 */
	suspend fun step(request: StepRequestParams): StepResponse

	/**
	 * Get the information about a thread.
	 *
	 * @param request The request definition of the thread.
	 * @return The information about the thread, or `null` if the thread does not exist.
	 */
	suspend fun threadInfo(request: ThreadInfoRequestParams): ThreadInfoResponse

	/**
	 * Get information about all the threads of the connected VM.
	 *
	 * @param request The parameters for the request.
	 * @return A [ThreadListResponse] containing a list of all known threads of the requested VM.
	 */
	suspend fun allThreads(request: ThreadListRequestParams): ThreadListResponse
}
