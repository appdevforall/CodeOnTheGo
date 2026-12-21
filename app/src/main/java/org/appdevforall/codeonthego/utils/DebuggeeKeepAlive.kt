package org.appdevforall.codeonthego.utils

import android.content.ContentProviderClient
import android.content.Context
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.slf4j.LoggerFactory
import kotlin.time.Duration

/**
 * Holds a client of a debugged app's runtime provider while the debugger stays attached
 * (ADFA-7162 F10). A provider's process ranks no lower than its clients, so while CoGo is in front
 * the app is not cached, and the cached-app freezer never tries it. Without this, an app started
 * with Debug (no log sender foreground service) is killed for "excessive binder traffic during
 * cached" about 40 s after CoGo comes to the front.
 *
 * The client is unstable: the death of a stable provider kills its clients, and that would be CoGo.
 */
internal object DebuggeeKeepAlive {
	private val log = LoggerFactory.getLogger(DebuggeeKeepAlive::class.java)

	// Nothing awaits the job, so a failure (a JDI error from the class prepare wait) would reach the
	// default handler and end CoGo; it only means the app is not held.
	private val scope =
		CoroutineScope(
			SupervisorJob() + Dispatchers.IO +
				CoroutineExceptionHandler { _, e -> log.error("Holding the debugged app failed", e) },
		)
	private var job: Job? = null

	/**
	 * Holds the client of [authority] once [appStarted], until the debugger detaches. When no VM is
	 * attached yet, waits up to [attachWithin] for one; [Duration.ZERO] does not wait.
	 */
	@Synchronized
	fun hold(
		context: Context,
		authority: String,
		state: StateFlow<DebuggerConnectionState>,
		attachWithin: Duration,
		appStarted: suspend () -> Boolean,
	) {
		job?.cancel()
		// The job outlives the caller, which can be an activity: keep only the application.
		val appContext = context.applicationContext
		job =
			scope.launch {
				// A launch that timed out can still attach late (ADFA-7162).
				if (state.value < DebuggerConnectionState.ATTACHED && attachWithin.isPositive()) {
					withTimeoutOrNull(attachWithin) { state.first { it >= DebuggerConnectionState.ATTACHED } }
				}
				// A fresh acquire starts a process that is not running, unarmed; once the VM is
				// gone there is nothing to keep.
				if (state.value < DebuggerConnectionState.ATTACHED) return@launch
				// Not before the process has attached. A client already waiting on the provider then
				// arms AMS's 10 s provider publish timeout, and an app held at a breakpoint in
				// attachBaseContext is killed (ADFA-7162 case 8). [appStarted] tells when the app is
				// past that point.
				val started =
					channelFlow {
						launch { send(appStarted()) }
						launch {
							state.first { it < DebuggerConnectionState.ATTACHED }
							send(false)
						}
					}.first()
				if (!started || state.value < DebuggerConnectionState.ATTACHED) {
					log.info("Not holding {}: the debugger detached before the app started", authority)
					return@launch
				}
				val client: ContentProviderClient =
					runCatching { appContext.contentResolver.acquireUnstableContentProviderClient(authority) }
						.onFailure { log.warn("Cannot hold {}", authority, it) }
						.getOrNull() ?: return@launch
				log.info("Holding {}", authority)
				try {
					state.first { it < DebuggerConnectionState.ATTACHED }
				} finally {
					client.close()
				}
			}
	}
}
