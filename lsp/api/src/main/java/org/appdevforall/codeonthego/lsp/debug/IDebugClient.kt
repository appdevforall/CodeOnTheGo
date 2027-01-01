package org.appdevforall.codeonthego.lsp.debug

/**
 * Represents a debugger client, usually the IDE.
 *
 * @author Akash Yadav
 */
interface IDebugClient : IDebugEventHandler {
	/**
	 * Whether to debug the VM that has just connected; [onAttach] follows if so. Any app on the phone
	 * can connect to the debugger, so a client that launched an app says here whether this is it.
	 *
	 * @param startCodes The codes that the VM's app holds, each given to it with the debugger's port
	 *   (ADFA-7720). Empty when the app was built without the target runtime.
	 */
	fun expectsVm(startCodes: Set<Long>): Boolean = true

	/**
	 * Called when something connected to the debugger, stopped answering, and was cut off. Debugging is
	 * not affected. [port] is its own port, which is all that Android tells about it.
	 */
	fun onStrangerCutOff(port: Int) {}

	/** Called whenever a command goes to the debugged application, very often and on any thread. Must not block. */
	fun onCommand() {}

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
