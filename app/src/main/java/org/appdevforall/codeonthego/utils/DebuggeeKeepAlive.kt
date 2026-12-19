package org.appdevforall.codeonthego.utils

import android.content.ContentProviderClient
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.slf4j.LoggerFactory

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
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private var job: Job? = null

	@Synchronized
	fun hold(
		context: Context,
		authority: String,
		state: StateFlow<DebuggerConnectionState>,
	) {
		job?.cancel()
		job =
			scope.launch {
				// A fresh acquire starts a process that is not running, unarmed; once the VM is
				// gone there is nothing to keep.
				if (state.value < DebuggerConnectionState.ATTACHED) return@launch
				val client: ContentProviderClient =
					runCatching { context.applicationContext.contentResolver.acquireUnstableContentProviderClient(authority) }
						.onFailure { log.warn("Cannot hold {}", authority, it) }
						.getOrNull() ?: return@launch
				try {
					state.first { it < DebuggerConnectionState.ATTACHED }
				} finally {
					client.close()
				}
			}
	}
}
