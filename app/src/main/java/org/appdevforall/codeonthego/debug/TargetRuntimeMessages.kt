package org.appdevforall.codeonthego.debug

import android.content.BroadcastReceiver
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * CoGo's side of the two messages between it and the target runtime in an app that it built
 * (ADFA-7720). Both are ordered broadcasts to the other's package, and neither starts an app. The
 * names and values must match the runtime's `PortQuestion` and `ExitReceiver`. With the first one CoGo
 * also gets a Binder of the app, to wake it.
 */
internal object TargetRuntimeMessages {
	private const val ACTION_DEBUG_PORT = "org.appdevforall.codeonthego.action.DEBUG_PORT"
	private const val EXTRA_IDE = "ide"

	/** The runtime takes it only from a holder of `permission.DEBUG_APPS`, which this app's manifest declares. */
	private const val ACTION_EXIT_APP = "org.appdevforall.codeonthego.action.EXIT_APP"
	private const val EXIT_REFUSED = 1

	private val log = LoggerFactory.getLogger(TargetRuntimeMessages::class.java)

	// Not the main thread: the app waits only 500 ms for its answer, and CoGo may be busy.
	private val handler by lazy { Handler(HandlerThread("cotg-debug-messages").apply { start() }.looper) }

	/** The app that was told the port last, while it is debugged. */
	@Volatile
	private var debugged: AppProcess? = null

	/**
	 * Wakes the debugged app if the phone froze it. Returns at once.
	 *
	 * Phones of itel, TECNO and Infinix freeze an app 27 s after it leaves the front, also one that is
	 * paused at a breakpoint, and then it answers no debugger command until it is in front again. A call
	 * into the app wakes it, and a ping is answered by Android's own code there, paused or not.
	 */
	fun wakeApp() {
		debugged?.ping()
	}

	/** Called when the app is no longer debugged. Android may freeze it then, and it ends a frozen app that is called. */
	fun forgetApp() {
		debugged = null
	}

	/**
	 * Runs [block], and meanwhile answers each app that asks for the debugger's port with [answerFor]
	 * its uid. Without this an app gets an empty answer at once.
	 *
	 * A broadcast does not tell who sent it. So the answer is a Binder, which the app calls for the
	 * port, and Android gives that call the app's own uid.
	 */
	suspend fun <T> answeringPort(
		context: Context,
		answerFor: (uid: Int) -> DebugSession.Answer?,
		block: suspend () -> T,
	): T {
		val answer = Bundle().apply { putBinder(EXTRA_IDE, PortBinder(answerFor)) }
		val receiver =
			object : BroadcastReceiver() {
				override fun onReceive(
					context: Context,
					intent: Intent,
				) {
					setResultExtras(answer)
				}
			}
		val filter = IntentFilter(ACTION_DEBUG_PORT)
		ContextCompat.registerReceiver(context, receiver, filter, null, handler, ContextCompat.RECEIVER_EXPORTED)
		try {
			return block()
		} finally {
			context.unregisterReceiver(receiver)
		}
	}

	/** Ends the app's process, and returns when it is gone; at once when the app does not run. */
	suspend fun exitApp(
		context: Context,
		packageName: String,
	): DebugSession.EndReply {
		val code = CompletableDeferred<Int>()
		val result =
			object : BroadcastReceiver() {
				override fun onReceive(
					context: Context,
					intent: Intent,
				) {
					code.complete(resultCode)
				}
			}
		val message = Intent(ACTION_EXIT_APP).setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
		context.sendOrderedBroadcast(message, null, result, handler, 0, null, null)
		return if (code.await() == EXIT_REFUSED) DebugSession.EndReply.REFUSED else DebugSession.EndReply.GONE
	}

	/** Its first transaction takes a Binder of the app and returns the port and the code, or zeros. An app may keep it and call it any time. */
	private class PortBinder(
		private val answerFor: (uid: Int) -> DebugSession.Answer?,
	) : Binder() {
		override fun onTransact(
			code: Int,
			data: Parcel,
			reply: Parcel?,
			flags: Int,
		): Boolean {
			if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
			val uid = getCallingUid()
			val answer = answerFor(uid)
			// Null from an app that was built before the runtime sent it.
			if (answer != null) debugged = data.readStrongBinder()?.let(::AppProcess)
			log.info("The app with uid {} asked for the debugger's port: {}", uid, if (answer != null) "told it" else "none")
			reply?.writeInt(answer?.port ?: 0)
			reply?.writeLong(answer?.code ?: 0)
			return true
		}
	}
}

/** A Binder that lives in the app's process. */
private class AppProcess(
	private val binder: IBinder,
) {
	@Volatile
	private var pingedAt = 0L
	private val pinging = AtomicBoolean()

	/** Returns at once, also when the app does not answer. */
	fun ping() {
		// JDI sends many commands in a row, and one ping is enough for them.
		if (SystemClock.elapsedRealtime() - pingedAt < INTERVAL_MS || !pinging.compareAndSet(false, true)) return
		pingedAt = SystemClock.elapsedRealtime()
		thread(isDaemon = true, name = "cotg-debug-wake") {
			try {
				binder.pingBinder()
			} finally {
				pinging.set(false)
			}
		}
	}

	private companion object {
		const val INTERVAL_MS = 500
	}
}

/** The installed app, as a debug launch needs it. */
internal class InstalledApp(
	private val context: Context,
	private val packageName: String,
) : DebugSession.App {
	/** The target runtime's provider; the suffix must match its `TargetRuntimeInstaller`. */
	private val authority = "$packageName.cotg-target-runtime"

	val runtimeUri: Uri get() = Uri.parse("content://$authority")

	// Any app can claim an authority that is free: one that is not this package's is no runtime of it.
	override fun uid(): Int? =
		context.packageManager
			.resolveContentProvider(authority, 0)
			?.takeIf { it.packageName == packageName }
			?.applicationInfo
			?.uid

	override suspend fun end() = TargetRuntimeMessages.exitApp(context, packageName)

	override fun hold(): AutoCloseable? = client()?.let { client -> AutoCloseable { client.close() } }

	/**
	 * While CoGo has it, Android does not freeze the app's process. Starts an app that does not run.
	 * Unstable: a stable reference would make Android kill CoGo when the app's process dies.
	 */
	fun client(): ContentProviderClient? = context.contentResolver.acquireUnstableContentProviderClient(authority)
}
