package org.appdevforall.codeonthego.sqlitedebugger

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.ContentProviderClient
import android.content.Context
import android.net.Uri
import android.os.RemoteException
import org.appdevforall.codeonthego.debug.AppKeepAlive
import org.appdevforall.codeonthego.debug.InstalledApp
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Holds apps by the provider of their target runtime, as the Java debugger does (ADFA-7225). */
internal class DebuggedAppProcesses(
	private val context: Context,
) : AppKeepAlive.System {
	// A frozen app may not accept the connection in time, but only a port that nobody has refuses it.
	override fun isListening(port: Int): Boolean =
		try {
			Socket().use { it.connect(InetSocketAddress(DEBUGGER_ADDRESS, port), CONNECT_TIMEOUT_MS) }
			true
		} catch (e: SocketTimeoutException) {
			true
		} catch (e: IOException) {
			false
		}

	override fun hold(applicationId: String): AppKeepAlive.Hold? {
		val app = InstalledApp(context, applicationId)
		if (app.uid() == null) return null
		return app.client()?.let { ClientHold(it, app.runtimeUri) }
	}

	// In front, on screen, or with a foreground service, which the Gradle build service has while a project is open.
	override fun keepsAwake(): Boolean {
		val state = RunningAppProcessInfo()
		ActivityManager.getMyMemoryState(state)
		return state.importance <= RunningAppProcessInfo.IMPORTANCE_VISIBLE
	}

	private class ClientHold(
		private val client: ContentProviderClient,
		private val uri: Uri,
	) : AppKeepAlive.Hold {
		// Any call into the app wakes it. This one does nothing there: the runtime keeps Android's own version.
		override fun wake(): Boolean =
			try {
				client.canonicalize(uri)
				true
			} catch (e: RemoteException) {
				false
			}

		override fun close() {
			client.close()
		}
	}

	private companion object {
		const val CONNECT_TIMEOUT_MS = 1_000

		// The only address the database debugger listens on. InetAddress.getLoopbackAddress() is ::1 on Android,
		// and nobody listens there. A unit test can't show that: on a computer it is 127.0.0.1.
		val DEBUGGER_ADDRESS: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
	}
}
