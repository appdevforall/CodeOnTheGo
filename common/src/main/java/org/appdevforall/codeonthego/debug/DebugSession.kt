package org.appdevforall.codeonthego.debug

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One debug launch of an app built with the target runtime (ADFA-7720): end the app's process, start
 * its activity, tell it the debugger's port when it asks, and wait for its VM to connect. Then keep
 * the process from being frozen while the VM is attached.
 *
 * The app asks for the port on every start, whoever started it. Only a process that starts after the
 * old one is gone, and before a VM is attached, gets it: see [answerFor].
 *
 * @param replacePrevious called when this launch can go ahead: the session before it is over. A launch
 *   that is refused earlier leaves that session attached and held.
 * @param wakeForMessages lets the app of the attached VM, if it is paused, receive [App.end], and none
 *   of its own code go on. Blocks.
 * @param endVm ends the process of the attached VM, if it is still there, through the debugger. That
 *   works on a paused app, too. Blocks.
 */
class DebugSession(
	private val app: App,
	private val listenPort: () -> Int,
	private val replacePrevious: () -> Unit,
	private val wakeForMessages: () -> Unit,
	private val endVm: () -> Unit,
	private val startActivity: suspend () -> Boolean,
	private val timeouts: Timeouts = Timeouts(),
) {
	/** The installed app. */
	interface App {
		/** The app's uid, or null when it is not installed or was built without the target runtime. */
		fun uid(): Int?

		/** Ends the app's process, and returns when it is gone; at once when the app does not run. */
		suspend fun end(): EndReply

		/** Keeps the running process from being frozen until it is closed. Blocks. */
		fun hold(): AutoCloseable?
	}

	enum class EndReply {
		GONE,

		/** The app was built by another CoGo, and goes on. */
		REFUSED,
	}

	data class Timeouts(
		// Each call to the previous VM.
		val oldVm: Duration = 5.seconds,
		// Below the 10 s after which Android gives up on a receiver that does not finish: its result
		// would look like that of a process that is gone.
		val end: Duration = 5.seconds,
		// From the activity start.
		val connect: Duration = 30.seconds,
		// From the attach. An app that dies in one of its own providers while CoGo waits for the runtime's is
		// started again by Android, without the debugger. After this time its providers are up.
		val hold: Duration = 3.seconds,
	)

	/** What the launched app is told: the debugger's port, and the code by which its VM is known. */
	data class Answer(
		val port: Int,
		val code: Long,
	)

	enum class State { IDLE, PREPARING, WAITING_FOR_VM, ATTACHED, ENDED }

	sealed interface Result {
		data object Attached : Result

		data class Failed(
			val failure: Failure,
		) : Result
	}

	enum class Failure {
		/** The app has no target runtime or refused CoGo, or CoGo does not listen for a VM. */
		COULD_NOT_REACH,

		/** The app's process did not end. */
		DID_NOT_STOP,

		START_FAILED,

		/** The app did not ask for the port, or its VM did not connect. */
		NOT_CONNECTED,
	}

	@Volatile
	var state: State = State.IDLE
		private set

	@Volatile
	private var uid: Int? = null

	// Not 0, which a VM has that got no answer.
	private val code = generateSequence(SecureRandom()::nextLong).first { it != 0L }

	private val lock = Any()
	private val attached = CompletableDeferred<Unit>()
	private var keepAlive: AutoCloseable? = null

	/** Whether CoGo could not hold the app's process, so that Android can freeze it while it is paused. */
	@Volatile
	var holdFailed = false
		private set

	suspend fun launch(): Result {
		val failure =
			withContext(NonCancellable) {
				try {
					prepareAndStart()
				} catch (e: Exception) {
					// Or a VM could still attach to a launch that the user was told has failed.
					end()
					throw e
				}
			}
		if (failure != null) return fail(failure)

		if (withTimeoutOrNull(timeouts.connect) { attached.await() } == null) {
			// A VM that attached just as the wait ran out is attached: keep it. Checked under the lock
			// that onVmAttached takes, so no VM can attach between this check and ENDED.
			val attachedLate =
				synchronized(lock) {
					(state == State.ATTACHED).also { if (!it) state = State.ENDED }
				}
			if (!attachedLate) return fail(Failure.NOT_CONNECTED)
		}
		return Result.Attached
	}

	/** The answer to an app's question for the debugger's port, given its uid; null for no debugger. */
	fun answerFor(asker: Int): Answer? {
		if (asker != uid || state != State.WAITING_FOR_VM) return null
		return listenPort().takeIf { it > 0 }?.let { Answer(it, code) }
	}

	/**
	 * Whether this launch waits for the VM that has just connected: one that knows its [code]. Any app
	 * on the phone can connect to the port, but only the launched one was told the code.
	 */
	fun expects(codes: Set<Long>): Boolean = state == State.WAITING_FOR_VM && code in codes

	/** Called when a VM connects. Returns false for a VM that this launch does not wait for. */
	fun onVmAttached(): Boolean {
		synchronized(lock) {
			if (state != State.WAITING_FOR_VM) return false
			state = State.ATTACHED
		}
		attached.complete(Unit)
		holdProcess()
		return true
	}

	/** Called when the VM disconnects: the session is over. */
	fun onVmDisconnected() {
		if (state == State.ATTACHED) end()
	}

	/** Ends the session. The app goes on. */
	fun end() {
		val held =
			synchronized(lock) {
				state = State.ENDED
				keepAlive.also { keepAlive = null }
			}
		held?.let { runCatching { it.close() } }
	}

	private suspend fun prepareAndStart(): Failure? {
		state = State.PREPARING
		uid = app.uid() ?: return Failure.COULD_NOT_REACH
		if (listenPort() <= 0) return Failure.COULD_NOT_REACH
		replacePrevious()

		// Nothing here resumes a paused app: its code would run on past the breakpoint until it is gone.
		bounded("Waking the previous VM", wakeForMessages)
		var reply = withTimeoutOrNull(timeouts.end) { app.end() }
		// The VM is there still if the app did not answer, or if another app was debugged before.
		bounded("Ending the previous VM", endVm)
		if (reply == null) {
			// Android may have started the app again for its activity, which app.end closes.
			log.warn("The app did not answer; asking again after the debugger ended it")
			reply = withTimeoutOrNull(timeouts.end) { app.end() }
		}
		when (reply) {
			null -> return Failure.DID_NOT_STOP
			EndReply.REFUSED -> return Failure.COULD_NOT_REACH
			EndReply.GONE -> Unit
		}

		// Before the start, and nothing in between: the app asks before startActivity returns, and
		// Android may restart its process by itself.
		state = State.WAITING_FOR_VM
		val started =
			try {
				startActivity()
			} catch (e: Exception) {
				log.warn("Starting the app failed", e)
				false
			}
		return if (started) null else Failure.START_FAILED
	}

	// On its own thread, and bounded: a frozen or dead process must not block the launch.
	private suspend fun bounded(
		what: String,
		call: () -> Unit,
	) {
		val done = CompletableDeferred<Unit>()
		thread(isDaemon = true, name = "cotg-debug-old-vm") {
			runCatching(call).onFailure { log.warn("{} failed", what, it) }
			done.complete(Unit)
		}
		if (withTimeoutOrNull(timeouts.oldVm) { done.await() } == null) log.warn("{} did not finish", what)
	}

	private fun fail(failure: Failure): Result {
		end()
		log.info("Debug launch failed: {}", failure)
		return Result.Failed(failure)
	}

	// The process may be frozen as a cached app while paused with CoGo in front. Off the caller's
	// thread: it blocks.
	private fun holdProcess() {
		thread(isDaemon = true, name = "cotg-debug-keepalive") {
			Thread.sleep(timeouts.hold.inWholeMilliseconds)
			// To hold an app that is gone would start it.
			if (state != State.ATTACHED) return@thread
			val hold =
				runCatching { checkNotNull(app.hold()) { "No provider client" } }
					.onFailure { log.warn("Cannot hold the app's process; Android may freeze it while it is paused", it) }
					.getOrNull()
			if (hold == null) {
				holdFailed = true
				return@thread
			}
			val keep =
				synchronized(lock) {
					(state == State.ATTACHED).also { if (it) keepAlive = hold }
				}
			if (!keep) runCatching { hold.close() }
		}
	}

	companion object {
		private val log = LoggerFactory.getLogger(DebugSession::class.java)
	}
}
