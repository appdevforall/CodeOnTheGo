package org.appdevforall.codeonthego.debug

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the apps awake whose database debugger is in use (ADFA-7225). Android freezes an app about a
 * minute after it leaves the front, and then its debugger answers nobody.
 *
 * An app is held until [letGo], which ends every hold at once when the project closes or a plugin that
 * uses the apps goes away, and for at most [lease] after the last [use], in case nobody calls [letGo].
 *
 * @param scope runs code that blocks
 */
class AppKeepAlive(
	private val scope: CoroutineScope,
	private val system: System,
	// AI-Agent-MCP asks every 20 s, but waits up to 60 s more for a server that does not answer.
	private val lease: Duration = 120.seconds,
) {
	/** An app, and the port that its debugger listens on. */
	data class App(
		val applicationId: String,
		val port: Int,
	)

	interface System {
		/** Whether something listens on [port] of this phone. True also for an app that is frozen and does not answer. */
		fun isListening(port: Int): Boolean

		/** Holds the app's process; null if that is not possible. Starts an app that does not run. */
		fun hold(applicationId: String): Hold?
	}

	interface Hold : AutoCloseable {
		/** Wakes the app if the phone froze it although it is held. False if its process is gone. Blocks while the app is paused. */
		fun wake(): Boolean
	}

	private val uses = HashMap<String, Channel<Int>>()

	/** Holds [apps] from now on, or for longer. Returns at once. */
	fun use(apps: List<App>) {
		synchronized(uses) {
			for (app in apps) {
				val ports =
					uses.getOrPut(app.applicationId) {
						Channel<Int>(Channel.CONFLATED).also { scope.launch { keep(app.applicationId, it) } }
					}
				ports.trySend(app.port)
			}
		}
	}

	/** Lets go of every app. An app that is still needed is held again by its next [use]. Returns at once. */
	fun letGo() {
		synchronized(uses) {
			// Ends the keeper, which closes its hold. A use it has already received can hold the app for a moment more.
			uses.values.forEach { it.cancel() }
			uses.clear()
		}
	}

	private suspend fun keep(
		applicationId: String,
		ports: Channel<Int>,
	) {
		var held: Held? = null
		try {
			while (true) {
				val port = withTimeoutOrNull(lease) { ports.receive() } ?: lastUse(applicationId, ports) ?: return
				if (held != null && (held.gone || held.port != port)) {
					held.close()
					held = null
				}
				// A port that refuses belongs to a process that has ended, and a hold would start the app again.
				if (held == null && system.isListening(port)) held = hold(applicationId)?.let { Held(it, port) }
				held?.wake()
			}
		} finally {
			held?.close()
			synchronized(uses) { uses.remove(applicationId, ports) }
		}
	}

	/** The use that came just as the lease ran out; without one the app is no longer in use. */
	private fun lastUse(
		applicationId: String,
		ports: Channel<Int>,
	): Int? =
		synchronized(uses) {
			ports.tryReceive().getOrNull().also { if (it == null) uses.remove(applicationId, ports) }
		}

	private fun hold(applicationId: String): Hold? =
		try {
			system.hold(applicationId)
		} catch (e: Exception) {
			log.warn("Cannot hold {}; Android may freeze it in the background", applicationId, e)
			null
		}

	private inner class Held(
		private val hold: Hold,
		val port: Int,
	) {
		@Volatile
		var gone = false
			private set
		private var waking: Job? = null

		// On its own: it does not return while a Java breakpoint has the app paused.
		fun wake() {
			if (waking?.isActive == true) return
			waking =
				scope.launch {
					gone =
						try {
							!hold.wake()
						} catch (e: Exception) {
							log.warn("Waking the app failed", e)
							true
						}
				}
		}

		fun close() {
			runCatching { hold.close() }
		}
	}

	private companion object {
		private val log = LoggerFactory.getLogger(AppKeepAlive::class.java)
	}
}
