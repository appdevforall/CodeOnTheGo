package org.appdevforall.sqlitedebugger

import android.os.IBinder
import android.os.RemoteException
import android.util.Log

/**
 * Whether Code on the Go's process, which sets breakpoints and resumes statements, is there. Android reports the
 * death of the process that owns a Binder, at once and also while this app's main thread is held. A process that is
 * only frozen in the background is not dead.
 */
internal class ClientLink(
	/** Called with true when the process has ended, and with false each time one connects. */
	private val onLost: (Boolean) -> Unit,
) {
	private var client: IBinder? = null

	@Synchronized
	fun connect(binder: IBinder) {
		// Code on the Go sends the same Binder each time it hears from the app.
		if (binder == client) return
		client = binder
		try {
			binder.linkToDeath({ disconnect(binder) }, 0)
		} catch (e: RemoteException) {
			disconnect(binder)
			return
		}
		onLost(false)
	}

	@Synchronized
	private fun disconnect(binder: IBinder) {
		// A process that has been replaced can be reported dead after its successor connected.
		if (binder != client) return
		client = null
		Log.w("SqliteDebugger", "Code on the Go has closed; SQL breakpoints pause nothing more until it is back")
		onLost(true)
	}
}
