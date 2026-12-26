package org.appdevforall.codeonthego.debug

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One debug launch of an app built with the target runtime (ADFA-7162): arm the runtime, end the
 * app's process, start its activity and wait for its VM to connect, then keep the process from
 * being frozen while the VM is attached.
 *
 * The runtime attaches the debugger on the next start of the app's main process when CoGo has armed
 * it. Arming starts the app if it is not running (a throwaway start, D9), so a VM that connects
 * before the arm reply is that start reading an old marker: [onVmAttached] refuses it.
 *
 * Calls into the app's process block and cannot be cancelled, only abandoned: each runs on its own
 * thread, and the next launch waits for an abandoned one before it calls again.
 */
class DebugSession(
	private val runtime: Runtime,
	private val listenPort: () -> Int,
	private val disposeVm: () -> Unit,
	private val startActivity: suspend () -> Boolean,
	private val timeouts: Timeouts = Timeouts(),
	private val abandoned: AbandonedCall = AbandonedCall(),
) {
	/** The last call that was abandoned, completed when it returns. Shared by every session of one launcher. */
	class AbandonedCall {
		@Volatile
		internal var done: CompletableDeferred<Unit>? = null
	}

	/** The app's runtime provider. */
	interface Runtime {
		/** An unstable client of the provider, starting the app if needed, or null if it did not publish. */
		fun acquire(): Client?

		/** Whether the installed app declares the provider; tells a build without it from a dead start. */
		fun isDeclared(): Boolean
	}

	/** One unstable client of the runtime provider. Its calls block. */
	interface Client {
		fun arm(port: Int): ArmReply

		fun exit(): ExitReply

		fun release()
	}

	enum class ArmReply {
		/** The marker is written. */
		ARMED,

		/** The runtime answered but did not write the marker (a bad port or a failed write). */
		NOT_ARMED,

		/** SecurityException: CoGo is not the caller the runtime trusts, or the build is not debuggable. */
		REFUSED,

		/** DeadObjectException: the process died before it answered. */
		DIED,
	}

	enum class ExitReply {
		/** DeadObjectException, the expected reply: the process killed itself. */
		DIED,

		/** Anything else; treated as a timeout. */
		OTHER,
	}

	data class Timeouts(
		// Above Android's provider-publish timeout (about 10 s, times the HW multiplier), which an
		// arm that starts the app waits out.
		val arm: Duration = 20.seconds,
		val exit: Duration = 5.seconds,
		// From the activity start.
		val connect: Duration = 30.seconds,
	)

	enum class State { IDLE, ARMING, LAUNCHING, WAITING_FOR_VM, ATTACHED, ENDED }

	sealed interface Result {
		data object Attached : Result

		data class Failed(
			val failure: Failure,
		) : Result
	}

	enum class Failure {
		/** The provider is missing, or refused CoGo. */
		COULD_NOT_REACH,

		/** A call into the app timed out, or exit did not end the process. */
		DID_NOT_STOP,

		/** The process died before it armed, twice. */
		STOPPED_WHILE_STARTING,

		START_FAILED,

		NOT_CONNECTED,
	}

	@Volatile
	var state: State = State.IDLE
		private set

	private val lock = Any()
	private var attached: CompletableDeferred<Unit>? = null
	private var keepAlive: Client? = null
	private var keepAliveWanted = false

	suspend fun launch(): Result {
		val result = withContext(NonCancellable) { armAndStart() }
		if (result != null) return finish(Result.Failed(result))

		val deadline = attached ?: return finish(Result.Failed(Failure.NOT_CONNECTED))
		val connected = withTimeoutOrNull(timeouts.connect) { deadline.await() } != null
		if (!connected) return finish(Result.Failed(Failure.NOT_CONNECTED), keepAttached = true)
		return Result.Attached
	}

	/**
	 * Called when a VM connects. Returns false for a VM to refuse: one that connects while arming
	 * is a throwaway start. A VM that connects with no launch waiting (an icon tap soon after a
	 * failed start) is kept.
	 */
	fun onVmAttached(): Boolean {
		synchronized(lock) {
			when (state) {
				State.ARMING -> {
					return false
				}

				State.LAUNCHING, State.WAITING_FOR_VM -> {
					state = State.ATTACHED
					keepAliveWanted = true
					attached?.complete(Unit)
				}

				// Too late: the launch already failed and said so, and no keep-alive would hold it.
				State.ENDED -> {
					return false
				}

				else -> {
					return true
				}
			}
		}
		holdProcess()
		return true
	}

	/** Called when the VM disconnects: the session is over. */
	fun onVmDisconnected() {
		synchronized(lock) {
			if (state == State.ATTACHED) state = State.ENDED
		}
		releaseKeepAlive()
	}

	/** Ends the session: releases the keep-alive. */
	fun end() {
		synchronized(lock) { state = State.ENDED }
		releaseKeepAlive()
	}

	private suspend fun armAndStart(): Failure? {
		abandoned.done?.let { pending ->
			if (withTimeoutOrNull(timeouts.arm) { pending.await() } == null) return Failure.DID_NOT_STOP
		}

		releaseKeepAlive()
		synchronized(lock) {
			state = State.ARMING
			attached = CompletableDeferred()
		}
		// Last before the arm: dispose resumes every suspended thread, so the arm and exit reach a
		// process that was paused at a breakpoint.
		// Bounded: a frozen or dead process must not block it, and the arm runs regardless.
		val disposed = call(timeouts.exit, track = false) { disposeVm() }
		if (disposed !is Call.Returned) log.warn("Disposing the previous VM did not finish: {}", disposed)

		val port = listenPort()
		var rearmed = false
		while (true) {
			val client = call(timeouts.arm) { runtime.acquire() }
			when (client) {
				is Call.TimedOut -> {
					return Failure.DID_NOT_STOP
				}

				is Call.Threw -> {
					log.warn("Acquiring the runtime provider failed", client.error)
					return Failure.COULD_NOT_REACH
				}

				is Call.Returned -> {
					val held = client.value
					if (held == null) {
						if (!runtime.isDeclared()) return Failure.COULD_NOT_REACH
						if (rearmed) return Failure.STOPPED_WHILE_STARTING
						rearmed = true
						continue
					}
					try {
						when (val reply = armOnce(held, port)) {
							null -> {
								return Failure.DID_NOT_STOP
							}

							ArmReply.REFUSED, ArmReply.NOT_ARMED -> {
								return Failure.COULD_NOT_REACH
							}

							ArmReply.DIED -> {
								if (rearmed) return Failure.STOPPED_WHILE_STARTING
								rearmed = true
								continue
							}

							ArmReply.ARMED -> {
								// The exit uses the arm's client and never re-acquires: a new acquire
								// could start the process again, or reach the next one.
								val exit = call(timeouts.exit) { held.exit() }
								if (exit !is Call.Returned || exit.value != ExitReply.DIED) return Failure.DID_NOT_STOP
							}
						}
					} finally {
						runCatching { held.release() }
					}
				}
			}
			break
		}

		synchronized(lock) { state = State.LAUNCHING }
		val started =
			try {
				startActivity()
			} catch (e: Exception) {
				log.warn("Starting the app failed", e)
				false
			}
		if (!started) return Failure.START_FAILED
		synchronized(lock) {
			if (state == State.LAUNCHING) state = State.WAITING_FOR_VM
		}
		return null
	}

	private suspend fun armOnce(
		client: Client,
		port: Int,
	): ArmReply? =
		when (val reply = call(timeouts.arm) { client.arm(port) }) {
			is Call.Returned -> {
				reply.value
			}

			is Call.Threw -> {
				log.warn("The arm call failed", reply.error)
				ArmReply.REFUSED
			}

			Call.TimedOut -> {
				null
			}
		}

	private fun finish(
		result: Result.Failed,
		keepAttached: Boolean = false,
	): Result {
		synchronized(lock) {
			// A VM that attached just as the wait ran out is attached: keep it. Checked under the lock
			// that onVmAttached takes, so no VM can attach between this check and ENDED.
			if (keepAttached && state == State.ATTACHED) return Result.Attached
			state = State.ENDED
			attached = null
		}
		releaseKeepAlive()
		log.info("Debug launch failed: {}", result.failure)
		return result
	}

	// The process may be frozen as a cached app while paused with CoGo in front; a held provider
	// client keeps it out of the freezer. Off the caller's thread: the acquire blocks.
	private fun holdProcess() {
		thread(isDaemon = true, name = "cotg-debug-keepalive") {
			val client = runCatching { runtime.acquire() }.getOrNull() ?: return@thread
			val keep =
				synchronized(lock) {
					val wanted = keepAliveWanted && state == State.ATTACHED
					if (wanted) keepAlive = client
					wanted
				}
			if (!keep) runCatching { client.release() }
		}
	}

	private fun releaseKeepAlive() {
		val client =
			synchronized(lock) {
				keepAliveWanted = false
				keepAlive.also { keepAlive = null }
			}
		client?.let { runCatching { it.release() } }
	}

	private sealed interface Call<out T> {
		data class Returned<T>(
			val value: T,
		) : Call<T>

		data class Threw(
			val error: Throwable,
		) : Call<Nothing>

		data object TimedOut : Call<Nothing>
	}

	/** @param track whether a later launch waits for this call if it is abandoned */
	private suspend fun <T> call(
		timeout: Duration,
		track: Boolean = true,
		block: () -> T,
	): Call<T> {
		val result = CompletableDeferred<Call<T>>()
		val done = CompletableDeferred<Unit>()
		// Set by whichever comes first: the reply, or the caller giving up on it.
		val claimed = AtomicBoolean(false)
		thread(isDaemon = true, name = "cotg-runtime-call") {
			val reply =
				try {
					Call.Returned(block())
				} catch (e: Throwable) {
					Call.Threw(e)
				}
			if (claimed.compareAndSet(false, true)) {
				result.complete(reply)
			} else {
				// Abandoned: release a client from a late acquire.
				((reply as? Call.Returned)?.value as? Client)?.let { runCatching { it.release() } }
			}
			done.complete(Unit)
		}
		val reply = withTimeoutOrNull(timeout) { result.await() }
		if (reply != null) return reply
		if (!claimed.compareAndSet(false, true)) return result.await()
		if (track) abandoned.done = done
		return Call.TimedOut
	}

	companion object {
		private val log = LoggerFactory.getLogger(DebugSession::class.java)
	}
}
