package org.appdevforall.codeonthego.sqlitedebugger

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import org.slf4j.LoggerFactory

/**
 * Asks a paired app's SQLite debugger to report its endpoint again (ADFA-7137). The app reports once, when its
 * server starts, and [DebuggerEndpointReceiver] drops a report from an app with no pairing row, so an app that was
 * already running when Code on the Go paired it would otherwise stay unknown until its process restarts. An app
 * that is not running gets nothing and starts nothing: the library listens only while its server runs, and reports
 * when it starts.
 */
object DebuggerEndpointAnnounce {
	/** Repeats the library's EndpointBroadcast.ANNOUNCE_ACTION; DebuggerEndpointContractTest pins it. */
	const val ACTION = "org.appdevforall.sqlitedebugger.ANNOUNCE"

	/** Repeat the library's EndpointBroadcast.CLIENT_ACTION and EXTRA_CLIENT; DebuggerEndpointContractTest pins them. */
	const val CLIENT_ACTION = "org.appdevforall.sqlitedebugger.CLIENT"
	const val EXTRA_CLIENT = "client"

	/** Answers no call. It dies with this process, which Android reports to each app that was given it. */
	private val client = Binder()

	private val log = LoggerFactory.getLogger(DebuggerEndpointAnnounce::class.java)

	/** Never throws: pairing goes ahead whether or not the app is there to hear this. */
	fun send(
		context: Context,
		applicationId: String,
	) {
		try {
			context.sendBroadcast(Intent(ACTION).setPackage(applicationId))
		} catch (e: Exception) {
			log.warn("Could not ask {} to report its SQLite debugger endpoint", applicationId, e)
		}
	}

	/**
	 * Tells an app that Code on the Go is here, and lets the app see it go: a statement paused at an SQL breakpoint
	 * would otherwise wait for ever (ADFA-7872). [token] is the one the app reported; it ignores any other, so a stale
	 * one does nothing. Never throws.
	 */
	fun sendClient(
		context: Context,
		applicationId: String,
		token: String,
	) {
		try {
			context.sendBroadcast(
				Intent(CLIENT_ACTION)
					.setPackage(applicationId)
					// The app's countdown may be running.
					.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
					.putExtra(DebuggerEndpointValidation.EXTRA_TOKEN, token)
					.putExtras(Bundle().apply { putBinder(EXTRA_CLIENT, client) }),
			)
		} catch (e: Exception) {
			log.warn("Could not tell {} that Code on the Go is running", applicationId, e)
		}
	}
}
