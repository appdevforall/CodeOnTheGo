package org.appdevforall.codeonthego.lsp.debug

/**
 * Represents a debugger client, usually the IDE.
 *
 * @author Akash Yadav
 */
interface IDebugClient : IDebugEventHandler {
	/**
	 * Called when the application being debugged has been attached to the client.
	 *
	 * @param client The client being debugged.
	 */
	fun onAttach(client: RemoteClient)

	/**
	 * Called when this debug client takes over an application that another one attached to, as a
	 * recreated editor does (ADFA-7758). Its breakpoints are already set.
	 *
	 * @param client The client being debugged.
	 * @param stop Where the application is paused, or `null` if it is running.
	 */
	fun onTakeOver(
		client: RemoteClient,
		stop: DebugStop?,
	)

	/**
	 * Called when the application being debugged has been disconnected.
	 *
	 * @param client The client that disconnected.
	 */
	fun onDisconnect(client: RemoteClient)
}
