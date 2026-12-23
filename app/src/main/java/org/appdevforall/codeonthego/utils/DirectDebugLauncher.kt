package org.appdevforall.codeonthego.utils

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.DeadObjectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.targetcontrol.TargetConnectionState
import org.appdevforall.codeonthego.targetcontrol.TargetConnections
import org.appdevforall.codeonthego.targetcontrol.TargetRuntimeContract
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Starts an app built with Debug so that it attaches to CoGo's debugger without Shizuku
 * (ADFA-7162). The app's wrap.sh adds a JDWP agent to the next start of its main process when it
 * finds the marker the runtime's provider writes on `armJdwp`, so the order is: no VM attached,
 * arm, end the running process, start the activity, wait for the connect.
 *
 * Phase 0 (ADFA-7719) facts this relies on: a provider call starts a stopped process and runs
 * before `Application.onCreate` returns; a held unstable client never restarts the process, but
 * a fresh acquire does, and its wrap.sh would eat the marker; `exitProcess` surfaces as a
 * [DeadObjectException]; a failed arm reply does not mean the marker was not written.
 */
class DirectDebugLauncher(
	private val packageName: String,
	private val runtime: RuntimePort,
	private val vm: VmPort,
	private val startActivity: suspend () -> Boolean,
	private val timeouts: Timeouts = Timeouts(),
) {
	/** Binder access to the target's runtime provider. */
	interface RuntimePort {
		/** An unstable client of the provider, or null when it cannot be reached. */
		fun acquire(): RuntimeClient?

		/**
		 * Whether the installed app declares the provider, exported. Tells an app with no runtime
		 * from one whose process died before the provider answered.
		 */
		fun isDeclared(): Boolean

		/**
		 * The running process's liveness, read without a call into it, or null when CoGo has no
		 * handle on it. Asks nothing of the process, so it works while the VM is suspended.
		 */
		fun runningProcess(): ProcessHandle?
	}

	fun interface ProcessHandle {
		fun isAlive(): Boolean
	}

	interface RuntimeClient {
		/** A blocking provider call; throws what the binder throws, the runtime's refusals included. */
		fun call(
			method: String,
			arg: String?,
		): Bundle?

		fun release()
	}

	/** The debugger's view of the VM it is attached to, if any. */
	interface VmPort {
		val isAttached: Boolean
		val isSuspended: Boolean

		/**
		 * The package of the attached VM's app, or null when none is attached or it is not known.
		 * A VM of another app than the one being launched has to be ended first.
		 */
		val attachedPackage: String?

		/** The port CoGo listens on for the app's JDWP agent. */
		val listenPort: Int

		/** JDI `VirtualMachine.exit`; returns at once. */
		fun exitVm()

		/** Suspends until a VM attaches or [timeout] passes; true when one attached. */
		suspend fun awaitAttach(timeout: Duration): Boolean
	}

	data class Timeouts(
		// A VM still attached when the new one connects makes the debugger refuse the new one.
		val noVm: Duration = 5.seconds,
		// Phase 0 worst reply 62 ms on the J7; the rest is a floor for slower phones.
		val arm: Duration = 2.seconds,
		val death: Duration = 2.seconds,
		// Phase 0 attach 1.48 s on the J7, from bind.
		val connect: Duration = 15.seconds,
		val pingInterval: Duration = 50.milliseconds,
	)

	sealed interface Result {
		data object Attached : Result

		/** The app has no CoGo runtime: it was not built with Debug and the experiment on. */
		data object NoRuntime : Result

		/**
		 * The runtime refused to arm: CoGo's signing certificate is not the one baked in at build
		 * time, the build is not debuggable, or the port was bad. The app was left alone.
		 */
		data object Refused : Result

		data object StartFailed : Result

		/**
		 * The app has the runtime, but its process died before the provider answered: the
		 * project's own wrap.sh failing is the usual cause, since it runs for every start.
		 */
		data object DidNotStart : Result

		/** Nothing attached within the connect timeout; a later connect still attaches. */
		data object NotConnected : Result

		/**
		 * The previous VM was still attached when the new start was due, or the process asked to
		 * exit after arming was still alive. The debugger takes one VM at a time, and a start into
		 * the old process runs unarmed, so either way the app would have run undebugged.
		 */
		data object PreviousVmAttached : Result
	}

	private enum class Arm { ARMED, MAYBE_ARMED }

	suspend fun launch(): Result {
		var retried = false
		while (true) {
			// From arming to the activity start nothing may cancel us: a cancelled launch would
			// leave a live marker for the next start the user makes, up to 30 s later.
			val started = withContext(NonCancellable) { armAndStart() }
			when (started) {
				is Started.Failed -> {
					return started.result
				}

				is Started.Ok -> {
					if (vm.awaitAttach(timeouts.connect)) return Result.Attached
					// A lost arm reply can mean the marker was never written; try once more.
					if (started.arm == Arm.MAYBE_ARMED && !retried) {
						retried = true
						log.info("No connect after a maybe-armed start; arming again")
						continue
					}
					return Result.NotConnected
				}
			}
		}
	}

	private sealed interface Started {
		data class Ok(
			val arm: Arm,
		) : Started

		data class Failed(
			val result: Result,
		) : Started
	}

	private suspend fun armAndStart(): Started {
		// The debugger takes one VM at a time, and one of another app is neither armed nor
		// replaced by this launch: left attached it would refuse the new VM. Its process does not
		// matter to this app's provider, so only its VM is waited for.
		val attachedElsewhere = vm.isAttached && vm.attachedPackage.let { it != null && it != packageName }
		val runningVm = vm.isAttached && !vm.isSuspended && !attachedElsewhere
		if (attachedElsewhere) {
			log.info("Ending the VM of {} before debugging {}", vm.attachedPackage, packageName)
			vm.exitVm()
			if (!awaitNoVm()) return Started.Failed(Result.PreviousVmAttached)
		} else if (vm.isAttached && vm.isSuspended) {
			// A suspended VM cannot answer the provider; end it before arming. The debugger sees
			// the VM go before the process dies, and a client acquired in between reaches the
			// dying process: its arm is lost and the app runs undebugged until the retry (device
			// run, bug 3). So wait for the process too.
			val old = runtime.runningProcess()
			vm.exitVm()
			if (!awaitNoVm()) return Started.Failed(Result.PreviousVmAttached)
			if (old != null) awaitGone(old)
		}

		var client = runtime.acquire() ?: return Started.Failed(noClientResult())
		var held = true
		val arm =
			try {
				val port = vm.listenPort.toString()
				// Before its control channel connects, a process suspended in Application.onCreate
				// has no handle, so a Restart reaches it dying: the call fails with
				// DeadObjectException and the marker may be lost. A fresh client starts the
				// process again, so arm that one at once rather than wait out the connect timeout.
				val giveUp = TimeSource.Monotonic.markNow() + timeouts.death
				var rearms = 0
				var reply = armCall(client, port)
				while (reply.isDeadObject() && rearms < MAX_REARMS && giveUp.hasNotPassedNow()) {
					if (++rearms > 1) delay(timeouts.pingInterval)
					log.info("The process died under the arm call; arming a fresh client ({})", rearms)
					client.release()
					held = false
					client = runtime.acquire() ?: return Started.Failed(noClientResult())
					held = true
					reply = armCall(client, port)
				}
				val outcome = armOutcome(reply) ?: return Started.Failed(Result.Refused)
				log.debug("Arm result: {}", outcome)

				if (runningVm) {
					// End a running VM whatever the arm reply said, and start nothing until the
					// process is gone: the debugger sees the VM disconnect before the process
					// dies, and an activity started into the dying process dies with it (F05).
					// exitProcess, not JDI exit, so ProcessExit closes the app's tasks first, or
					// Android's cleanup after the death can restart the process unarmed or remove
					// the task the new activity starts into. JDI exit only if that fails.
					// A process that outlives both would take the start unarmed, so stop here.
					if (!awaitDeath(client, askToExit = true)) {
						vm.exitVm()
						if (!awaitDeath(client, askToExit = false)) return Started.Failed(Result.PreviousVmAttached)
					}
				} else if (outcome == Arm.ARMED) {
					// After a maybe-armed reply the process is dead or dying (Phase 0); asking it to
					// exit again would only cost the death timeout.
					if (!awaitDeath(client, askToExit = true)) return Started.Failed(Result.PreviousVmAttached)
				}
				outcome
			} finally {
				if (held) client.release()
			}

		if (!awaitNoVm()) return Started.Failed(Result.PreviousVmAttached)
		if (!startActivity()) return Started.Failed(Result.StartFailed)
		return Started.Ok(arm)
	}

	private suspend fun armCall(
		client: RuntimeClient,
		port: String,
	) = callAbandonable(timeouts.arm) { client.call(TargetRuntimeContract.METHOD_ARM_JDWP, port) }

	/** How the arm call went; null when the runtime refused. */
	private fun armOutcome(reply: Call): Arm? =
		when (reply) {
			is Call.Returned -> {
				when (reply.value?.getBoolean(TargetRuntimeContract.KEY_ARMED, false)) {
					true -> Arm.ARMED
					false -> null
					null -> Arm.MAYBE_ARMED
				}
			}

			// The binder carries the runtime's SecurityException back to us: a refusal, not a lost
			// reply.
			is Call.Threw -> {
				if (reply.error is SecurityException) null else Arm.MAYBE_ARMED
			}

			Call.TimedOut -> {
				Arm.MAYBE_ARMED
			}
		}

	private fun noClientResult() = if (runtime.isDeclared()) Result.DidNotStart else Result.NoRuntime

	private fun Call.isDeadObject() = this is Call.Threw && error is DeadObjectException

	/**
	 * Waits for the binder to die, after asking the process to exit when [askToExit]. Never
	 * acquires a new client: that would start the process again. Returns whether it died.
	 */
	private suspend fun awaitDeath(
		client: RuntimeClient,
		askToExit: Boolean,
	): Boolean {
		if (askToExit) {
			val exit = callAbandonable(timeouts.death) { client.call(TargetRuntimeContract.METHOD_EXIT_PROCESS, null) }
			if (exit is Call.Threw && exit.error is DeadObjectException) return true
		}

		// A reply that beat the death: ping until the binder is dead.
		return withTimeoutOrNull(timeouts.death) {
			while (true) {
				val ping = callAbandonable(timeouts.death) { client.call(TargetRuntimeContract.METHOD_PING, null) }
				if (ping is Call.Threw && ping.error is DeadObjectException) break
				delay(timeouts.pingInterval)
			}
			true
		} ?: false.also { log.warn("The app's process did not exit in {}", timeouts.death) }
	}

	private suspend fun awaitGone(process: ProcessHandle) {
		withTimeoutOrNull(timeouts.death) {
			while (process.isAlive()) delay(timeouts.pingInterval)
			true
		} ?: log.warn("The app's process did not exit in {}", timeouts.death)
	}

	private suspend fun awaitNoVm(): Boolean =
		withTimeoutOrNull(timeouts.noVm) {
			while (vm.isAttached) delay(timeouts.pingInterval)
			true
		} ?: false.also { log.warn("A VM is still attached after {}", timeouts.noVm) }

	private sealed interface Call {
		data class Returned(
			val value: Bundle?,
		) : Call

		data class Threw(
			val error: Throwable,
		) : Call

		data object TimedOut : Call
	}

	// withTimeout cannot interrupt a blocked binder call, so each call gets a thread that is
	// abandoned when it overruns.
	private suspend fun callAbandonable(
		timeout: Duration,
		block: () -> Bundle?,
	): Call {
		val result = CompletableDeferred<Call>()
		thread(isDaemon = true, name = "cotg-runtime-call") {
			result.complete(
				try {
					Call.Returned(block())
				} catch (e: Throwable) {
					Call.Threw(e)
				},
			)
		}
		return withTimeoutOrNull(timeout) { result.await() } ?: Call.TimedOut
	}

	companion object {
		private val log = LoggerFactory.getLogger(DirectDebugLauncher::class.java)

		// A process that dies under an arm call is replaced by a start of the next acquire; a few
		// tries cover one that is still dying, and timeouts.death bounds them in time.
		private const val MAX_REARMS = 3

		/** How long a launch that ended NotConnected still waits for the VM; the debugger service's stop delay. */
		private val LATE_ATTACH = 60.seconds

		// Debug, Restart and the overlay can each start a launch; two at once would arm, kill and
		// start the same app in an interleaved order.
		private val launching = Mutex()

		// Closed by the notice coroutine when its wait ends, not by a time mark: the editor's stop
		// runnable is posted after the mark would be taken, so at 60 s it fired first and unbound
		// the service, and the notice found no expected package and said nothing.
		private val lateAttach = LateAttachWindows()

		/**
		 * True while a launch runs or the app it started can still attach late. The editor keeps
		 * the debugger service bound until then: Restart starts a launch without restarting the
		 * service's stop delay, which was posted when the old VM detached (ADFA-7162).
		 */
		fun mayStillAttach(): Boolean = launching.isLocked || lateAttach.isOpen

		// Outlives the launch call, which returns before a late attach can happen. A failure here
		// is only a missed notice and must not take CoGo down.
		private val notices =
			CoroutineScope(
				SupervisorJob() + Dispatchers.Main +
					CoroutineExceptionHandler { _, e -> log.error("A debug launch notice failed", e) },
			)

		// Counts launches, so a notice of an older one can tell a newer launch has replaced it.
		private val launchGeneration = AtomicInteger()

		private fun connectedControl(state: TargetConnectionState = TargetConnections.INSTANCE.state.value) =
			(state as? TargetConnectionState.Connected)?.control?.asBinder()

		/**
		 * Debug-launches [packageName] against the running debugger and tells the user when it
		 * cannot. Returns true when the app attached or may still attach: then the caller keeps the
		 * debugger running.
		 */
		suspend fun launch(
			context: Context,
			packageName: String,
		): Boolean {
			if (!launching.tryLock()) {
				// The launch under way owns the debugger service; false would make the caller drop it.
				log.info("A debug launch is already running; ignoring the launch of {}", packageName)
				return true
			}
			try {
				// The caller's scope can end (editor destroyed) while the started app connects;
				// finish anyway, or the attached app is never kept alive (F10) and a late attach
				// is never reported. Bounded by the connect waits.
				return withContext(NonCancellable) { launchLocked(context.applicationContext, packageName) }
			} finally {
				launching.unlock()
			}
		}

		@OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC
		private suspend fun launchLocked(
			context: Context,
			packageName: String,
		): Boolean {
			val debugClient = IDEDebugClientImpl.getInstance()
			val port = JdwpOptions.activeJdwpPort()
			if (debugClient == null || port <= 0) {
				log.error("Debugger is not listening (client={}, port={})", debugClient, port)
				flashError(R.string.debugger_not_ready)
				return false
			}
			val intent =
				context.packageManager.getLaunchIntentForPackage(packageName) ?: run {
					flashError(R.string.msg_app_launch_failed)
					return false
				}
			val generation = launchGeneration.incrementAndGet()
			TargetConnections.INSTANCE.expect(packageName)

			// Off the main thread: acquiring the client can start the app's process (Phase 0: up
			// to 466 ms).
			val result =
				withContext(Dispatchers.IO) {
					DirectDebugLauncher(
						packageName = packageName,
						runtime = ContentProviderRuntime(context, packageName),
						vm = DebugClientVm(debugClient, port),
						startActivity = {
							withContext(Dispatchers.Main.immediate) {
								runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
									.onFailure { log.error("Failed to start {}", packageName, it) }
									.isSuccess
							}
						},
					).launch()
				}
			log.info("Direct debug launch of {}: {}", packageName, result)

			when (result) {
				Result.Attached -> {
					holdWhileAttached(context, packageName, intent, debugClient, attachWithin = Duration.ZERO)
				}

				Result.NoRuntime -> {
					flashError(R.string.err_debugger_no_runtime)
				}

				Result.Refused -> {
					flashError(R.string.err_debugger_refused)
				}

				Result.StartFailed -> {
					flashError(R.string.msg_app_launch_failed)
				}

				Result.DidNotStart -> {
					flashError(R.string.err_debugger_app_did_not_start)
				}

				Result.NotConnected -> {
					// A slow start can still connect, so keep the app alive if it does.
					holdWhileAttached(context, packageName, intent, debugClient, attachWithin = LATE_ATTACH)
					// Opened before launch() returns, so it is open when the caller posts its stop,
					// and right before the launch whose body closes it, so nothing can throw between.
					val closeLateAttach = lateAttach.open()
					// Only once the late attach has failed too: before then the app's start is on
					// screen, and the bar would first show when CoGo returns at the breakpoint,
					// already wrong (device run, case 2b). ATOMIC: the body, and so the close,
					// always runs.
					notices.launch(start = CoroutineStart.ATOMIC) {
						try {
							val attached =
								withTimeoutOrNull(LATE_ATTACH) {
									debugClient.connectionStateFlow.first { it >= DebuggerConnectionState.ATTACHED }
								}
							// A newer launch, or the end of the session (the debugger service clears
							// the expected package), makes the notice false or moot.
							val latest = launchGeneration.get() == generation
							val live = TargetConnections.INSTANCE.expectedPackage == packageName
							if (attached == null && latest && live) flashError(R.string.err_debugger_not_connected_yet)
						} finally {
							closeLateAttach()
						}
					}
				}

				Result.PreviousVmAttached -> {
					flashError(R.string.err_debugger_previous_vm_attached)
				}
			}
			return result == Result.Attached || result == Result.NotConnected
		}

		private fun holdWhileAttached(
			context: Context,
			packageName: String,
			intent: Intent,
			debugClient: IDEDebugClientImpl,
			attachWithin: Duration,
		) {
			val authority = TargetRuntimeContract.authority(packageName)
			// An activity-alias names its class in targetActivity.
			val activity = context.packageManager.resolveActivity(intent, 0)?.activityInfo
			val activityClass = activity?.targetActivity ?: activity?.name
			// The new process is still at its VM start or just past it, or not yet attached, so too
			// early to have connected; a connection now is the replaced (or unarmed) process's.
			val oldControl = connectedControl()
			// Whichever comes first. The app connects its control channel only once
			// bindApplication has returned, so after a breakpoint in Application code too,
			// when the activity can wait until the user returns to the app (ADFA-7162 K1).
			DebuggeeKeepAlive.hold(context, authority, debugClient.connectionStateFlow, attachWithin) {
				channelFlow {
					launch {
						TargetConnections.INSTANCE.state.first { connectedControl(it).let { c -> c != null && c !== oldControl } }
						send(true)
					}
					launch { send(activityClass != null && debugClient.awaitClassPrepared(activityClass)) }
				}.first { it }
			}
		}
	}

	private class ContentProviderRuntime(
		private val context: Context,
		private val packageName: String,
	) : RuntimePort {
		private val authority = TargetRuntimeContract.authority(packageName)

		override fun acquire(): RuntimeClient? {
			// An app built before the provider was exported refuses with a SecurityException.
			val client =
				runCatching { context.contentResolver.acquireUnstableContentProviderClient(authority) }
					.onFailure { log.warn("Cannot acquire {}", authority, it) }
					.getOrNull() ?: return null
			return object : RuntimeClient {
				override fun call(
					method: String,
					arg: String?,
				): Bundle? = client.call(method, arg, null)

				override fun release() {
					client.close()
				}
			}
		}

		override fun isDeclared(): Boolean =
			runCatching { context.packageManager.resolveContentProvider(authority, 0)?.exported == true }
				.onFailure { log.warn("Could not resolve the runtime provider {}", authority, it) }
				.getOrDefault(false)

		// The control channel the app connected, if it got that far: a breakpoint before
		// bindApplication returned leaves none.
		override fun runningProcess(): ProcessHandle? {
			val connected = TargetConnections.INSTANCE.state.value as? TargetConnectionState.Connected ?: return null
			if (connected.packageName != packageName) return null
			val binder = connected.control.asBinder() ?: return null
			return ProcessHandle { binder.isBinderAlive }
		}
	}

	private class DebugClientVm(
		private val client: IDEDebugClientImpl,
		override val listenPort: Int,
	) : VmPort {
		override val isAttached: Boolean
			get() = client.isVmConnected()

		override val isSuspended: Boolean
			get() = client.isVmSuspended()

		override val attachedPackage: String?
			get() = client.attachedPackage

		override fun exitVm() {
			client.killVm()
		}

		override suspend fun awaitAttach(timeout: Duration): Boolean =
			withTimeoutOrNull(timeout) {
				client.connectionStateFlow.first { it >= DebuggerConnectionState.ATTACHED }
			} != null
	}
}
