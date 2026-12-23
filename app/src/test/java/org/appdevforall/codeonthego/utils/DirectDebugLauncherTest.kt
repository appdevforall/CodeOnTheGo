package org.appdevforall.codeonthego.utils

import android.app.Application
import android.os.Bundle
import android.os.DeadObjectException
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.targetcontrol.TargetRuntimeContract.KEY_ARMED
import org.appdevforall.codeonthego.targetcontrol.TargetRuntimeContract.METHOD_ARM_JDWP
import org.appdevforall.codeonthego.targetcontrol.TargetRuntimeContract.METHOD_EXIT_PROCESS
import org.appdevforall.codeonthego.targetcontrol.TargetRuntimeContract.METHOD_PING
import org.appdevforall.codeonthego.utils.DirectDebugLauncher.Result
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

// Real time, not runTest: the launcher's binder calls run on real threads, which virtual time
// would time out before they return.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DirectDebugLauncherTest {
	private companion object {
		const val PACKAGE = "com.example.app"
	}

	private val events = CopyOnWriteArrayList<String>()
	private val armArgs = CopyOnWriteArrayList<String?>()

	private fun armedReply(armed: Boolean = true) = Bundle().apply { putBoolean(KEY_ARMED, armed) }

	private val fastTimeouts =
		DirectDebugLauncher.Timeouts(
			noVm = 200.milliseconds,
			arm = 200.milliseconds,
			death = 200.milliseconds,
			connect = 200.milliseconds,
			pingInterval = 10.milliseconds,
		)

	private inner class FakeClient(
		val onCall: (String) -> Bundle?,
	) : DirectDebugLauncher.RuntimeClient {
		override fun call(
			method: String,
			arg: String?,
		): Bundle? {
			events += method
			if (method == METHOD_ARM_JDWP) armArgs += arg
			return onCall(method)
		}

		override fun release() {
			events += "release"
		}
	}

	private inner class FakeRuntime(
		private val client: FakeClient?,
		private val declared: Boolean,
		private val process: DirectDebugLauncher.ProcessHandle?,
	) : DirectDebugLauncher.RuntimePort {
		override fun acquire(): DirectDebugLauncher.RuntimeClient? {
			events += "acquire"
			return client
		}

		override fun isDeclared() = declared

		override fun runningProcess() = process
	}

	/** Alive for its first [aliveChecks] checks, then dead. */
	private inner class FakeProcess(
		private val aliveChecks: Int,
	) : DirectDebugLauncher.ProcessHandle {
		var checks = 0

		override fun isAlive(): Boolean {
			val alive = checks++ < aliveChecks
			if (!alive) events += "processGone"
			return alive
		}
	}

	private inner class FakeVm(
		var attached: Boolean = false,
		var suspended: Boolean = false,
		val attachesOnConnect: Boolean = true,
		val detachesOnExit: Boolean = true,
		override val attachedPackage: String? = PACKAGE,
	) : DirectDebugLauncher.VmPort {
		override val isAttached get() = attached
		override val isSuspended get() = suspended
		override val listenPort = 4242

		override fun exitVm() {
			events += "exitVm"
			if (detachesOnExit) {
				attached = false
				suspended = false
			}
		}

		override suspend fun awaitAttach(timeout: Duration): Boolean {
			events += "awaitAttach"
			return attachesOnConnect
		}
	}

	private val armedThenDies: (String) -> Bundle? = { method ->
		when (method) {
			METHOD_ARM_JDWP -> armedReply()
			else -> throw DeadObjectException()
		}
	}

	private fun launcher(
		client: FakeClient?,
		vm: FakeVm = FakeVm(),
		declared: Boolean = client != null,
		process: DirectDebugLauncher.ProcessHandle? = null,
	) = DirectDebugLauncher(
		packageName = PACKAGE,
		runtime = FakeRuntime(client, declared, process),
		vm = vm,
		startActivity = {
			events += "start"
			true
		},
		timeouts = fastTimeouts,
	)

	@Test
	fun `arms, ends the process, then starts the activity`() =
		runBlocking<Unit> {
			val result = launcher(FakeClient(armedThenDies)).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events)
				.containsExactly("acquire", METHOD_ARM_JDWP, METHOD_EXIT_PROCESS, "release", "start", "awaitAttach")
				.inOrder()
			assertThat(armArgs).containsExactly("4242")
		}

	@Test
	fun `an arm reply of false is a refusal, and the app is left alone`() =
		runBlocking<Unit> {
			val result = launcher(FakeClient { armedReply(armed = false) }).launch()

			assertThat(result).isEqualTo(Result.Refused)
			assertThat(events).containsExactly("acquire", METHOD_ARM_JDWP, "release").inOrder()
		}

	@Test
	fun `a SecurityException from arm is a refusal, not a lost reply`() =
		runBlocking<Unit> {
			val result = launcher(FakeClient { throw SecurityException("wrong cert") }).launch()

			assertThat(result).isEqualTo(Result.Refused)
			assertThat(events).containsExactly("acquire", METHOD_ARM_JDWP, "release").inOrder()
		}

	@Test
	fun `exitProcess throwing DeadObjectException is the death signal, no ping`() =
		runBlocking<Unit> {
			launcher(FakeClient(armedThenDies)).launch()

			assertThat(events).doesNotContain(METHOD_PING)
		}

	@Test
	fun `a reply that beats the death is followed by pings until the binder dies`() =
		runBlocking<Unit> {
			var pings = 0
			val client =
				FakeClient { method ->
					when (method) {
						METHOD_ARM_JDWP -> armedReply()
						METHOD_EXIT_PROCESS -> Bundle()
						else -> if (++pings < 3) Bundle() else throw DeadObjectException()
					}
				}

			launcher(client).launch()

			assertThat(pings).isEqualTo(3)
			assertThat(events.indexOf("start")).isGreaterThan(events.lastIndexOf(METHOD_PING))
		}

	@Test
	fun `no runtime provider gives NoRuntime and starts nothing`() =
		runBlocking<Unit> {
			val result = launcher(client = null).launch()

			assertThat(result).isEqualTo(Result.NoRuntime)
			assertThat(events).doesNotContain("start")
		}

	@Test
	fun `a declared provider that cannot be reached means the app did not start, not NoRuntime`() =
		runBlocking<Unit> {
			val result = launcher(client = null, declared = true).launch()

			assertThat(result).isEqualTo(Result.DidNotStart)
			assertThat(events).doesNotContain("start")
		}

	@Test
	fun `a suspended VM is ended before arming`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = true)

			launcher(FakeClient(armedThenDies), vm).launch()

			assertThat(events.indexOf("exitVm")).isLessThan(events.indexOf(METHOD_ARM_JDWP))
		}

	@Test
	fun `a suspended VM's process is gone before a client is acquired`() =
		runBlocking<Unit> {
			val process = FakeProcess(aliveChecks = 3)

			val result = launcher(FakeClient(armedThenDies), FakeVm(attached = true, suspended = true), process = process).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events.indexOf("processGone")).isGreaterThan(events.indexOf("exitVm"))
			assertThat(events.indexOf("acquire")).isGreaterThan(events.indexOf("processGone"))
		}

	@Test
	fun `a suspended VM's process that outlives the timeout does not stop the launch`() =
		runBlocking<Unit> {
			val result =
				launcher(FakeClient(armedThenDies), FakeVm(attached = true, suspended = true), process = { true }).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events).contains("start")
		}

	// A process that dies takes its VM with it.
	private fun armedThenDiesWith(vm: FakeVm): (String) -> Bundle? =
		{ method ->
			when (method) {
				METHOD_ARM_JDWP -> {
					armedReply()
				}

				else -> {
					vm.attached = false
					throw DeadObjectException()
				}
			}
		}

	@Test
	fun `a running VM is armed first, then ended through exitProcess, not JDI`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false)

			val result = launcher(FakeClient(armedThenDiesWith(vm)), vm).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events).doesNotContain("exitVm")
			assertThat(events.indexOf(METHOD_EXIT_PROCESS)).isGreaterThan(events.indexOf(METHOD_ARM_JDWP))
			assertThat(events.indexOf("start")).isGreaterThan(events.indexOf(METHOD_EXIT_PROCESS))
		}

	@Test
	fun `a running VM whose process outlives exitProcess is ended through JDI`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false)
			// The process ignores exitProcess and dies only once JDI ends its VM.
			val client =
				FakeClient { method ->
					when {
						method == METHOD_ARM_JDWP -> armedReply()
						"exitVm" in events -> throw DeadObjectException()
						else -> Bundle()
					}
				}

			val result = launcher(client, vm).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events.indexOf("exitVm")).isGreaterThan(events.indexOf(METHOD_EXIT_PROCESS))
			assertThat(events.indexOf("start")).isGreaterThan(events.indexOf("exitVm"))
		}

	@Test
	fun `a running VM whose process outlives JDI exit too starts nothing`() =
		runBlocking<Unit> {
			val client =
				FakeClient { method ->
					when (method) {
						METHOD_ARM_JDWP -> armedReply()
						else -> Bundle()
					}
				}

			val result = launcher(client, FakeVm(attached = true, suspended = false)).launch()

			assertThat(result).isEqualTo(Result.PreviousVmAttached)
			assertThat(events).contains("exitVm")
			assertThat(events).contains("release")
			assertThat(events).doesNotContain("start")
			assertThat(events).doesNotContain("awaitAttach")
		}

	@Test
	fun `an armed process that outlives exitProcess starts nothing`() =
		runBlocking<Unit> {
			val client =
				FakeClient { method ->
					when (method) {
						METHOD_ARM_JDWP -> armedReply()
						else -> Bundle()
					}
				}

			val result = launcher(client).launch()

			assertThat(result).isEqualTo(Result.PreviousVmAttached)
			assertThat(events).contains("release")
			assertThat(events).doesNotContain("start")
			assertThat(events).doesNotContain("awaitAttach")
		}

	@Test
	fun `a running VM is started again only after its process has died`() =
		runBlocking<Unit> {
			var pings = 0
			val vm = FakeVm(attached = true, suspended = false)
			val client =
				FakeClient { method ->
					when (method) {
						METHOD_ARM_JDWP -> armedReply()
						METHOD_EXIT_PROCESS -> Bundle()
						else -> if (++pings < 3) Bundle() else armedThenDiesWith(vm)(method)
					}
				}

			launcher(client, vm).launch()

			assertThat(pings).isEqualTo(3)
			assertThat(events).doesNotContain("exitVm")
			assertThat(events.indexOf("start")).isGreaterThan(events.lastIndexOf(METHOD_PING))
		}

	@Test
	fun `a suspended VM that stays attached stops the launch before arming`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = true, detachesOnExit = false)

			val result = launcher(FakeClient(armedThenDies), vm).launch()

			assertThat(result).isEqualTo(Result.PreviousVmAttached)
			assertThat(events).containsExactly("exitVm")
		}

	@Test
	fun `a running VM that stays attached after its process died starts nothing`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false, detachesOnExit = false)

			val result = launcher(FakeClient(armedThenDies), vm).launch()

			assertThat(result).isEqualTo(Result.PreviousVmAttached)
			assertThat(events).doesNotContain("start")
			assertThat(events).doesNotContain("awaitAttach")
		}

	@Test
	fun `a refusal leaves a running VM alone`() =
		runBlocking<Unit> {
			val result = launcher(FakeClient { armedReply(armed = false) }, FakeVm(attached = true, suspended = false)).launch()

			assertThat(result).isEqualTo(Result.Refused)
			assertThat(events).containsExactly("acquire", METHOD_ARM_JDWP, "release").inOrder()
		}

	@Test
	fun `a running VM is ended even when the arm reply was lost`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false)
			val client =
				FakeClient { method ->
					if (method == METHOD_ARM_JDWP) {
						null
					} else {
						vm.attached = false
						throw DeadObjectException()
					}
				}

			launcher(client, vm).launch()

			assertThat(events.indexOf(METHOD_EXIT_PROCESS)).isGreaterThan(events.indexOf(METHOD_ARM_JDWP))
			assertThat(events.indexOf("start")).isGreaterThan(events.indexOf(METHOD_EXIT_PROCESS))
		}

	@Test
	fun `a hung arm call is abandoned at its timeout and counts as maybe armed`() =
		runBlocking<Unit> {
			val never = CountDownLatch(1)
			val client =
				FakeClient { method ->
					if (method == METHOD_ARM_JDWP) never.await()
					throw DeadObjectException()
				}

			val result = withTimeoutOrNull(5_000) { launcher(client).launch() }
			never.countDown()

			assertThat(result).isEqualTo(Result.Attached)
			// Maybe armed: the process is dead or dying, so no exit call.
			assertThat(events).doesNotContain(METHOD_EXIT_PROCESS)
			assertThat(events).contains("start")
		}

	@Test
	fun `a maybe-armed start with no connect is retried once`() =
		runBlocking<Unit> {
			val client = FakeClient { method -> if (method == METHOD_ARM_JDWP) null else throw DeadObjectException() }

			val result = launcher(client, FakeVm(attachesOnConnect = false)).launch()

			assertThat(result).isEqualTo(Result.NotConnected)
			assertThat(events.count { it == METHOD_ARM_JDWP }).isEqualTo(2)
			assertThat(events.count { it == "start" }).isEqualTo(2)
		}

	@Test
	fun `an armed start with no connect is not retried`() =
		runBlocking<Unit> {
			val result = launcher(FakeClient(armedThenDies), FakeVm(attachesOnConnect = false)).launch()

			assertThat(result).isEqualTo(Result.NotConnected)
			assertThat(events.count { it == METHOD_ARM_JDWP }).isEqualTo(1)
		}

	@Test
	fun `a running VM of another app is ended before this app is armed`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false, attachedPackage = "com.example.other")

			val result = launcher(FakeClient(armedThenDies), vm).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events.indexOf("exitVm")).isLessThan(events.indexOf("acquire"))
			assertThat(events.indexOf("acquire")).isLessThan(events.indexOf(METHOD_ARM_JDWP))
			assertThat(events.indexOf("start")).isGreaterThan(events.indexOf(METHOD_ARM_JDWP))
		}

	@Test
	fun `a VM of another app that stays attached stops the launch before arming`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false, detachesOnExit = false, attachedPackage = "com.example.other")

			val result = launcher(FakeClient(armedThenDies), vm).launch()

			assertThat(result).isEqualTo(Result.PreviousVmAttached)
			assertThat(events).containsExactly("exitVm")
		}

	@Test
	fun `a running VM whose package is not known is treated as this app's`() =
		runBlocking<Unit> {
			val vm = FakeVm(attached = true, suspended = false, attachedPackage = null)

			launcher(FakeClient(armedThenDiesWith(vm)), vm).launch()

			assertThat(events).doesNotContain("exitVm")
			assertThat(events.indexOf(METHOD_EXIT_PROCESS)).isGreaterThan(events.indexOf(METHOD_ARM_JDWP))
		}

	@Test
	fun `an arm call that finds the process dying is made again on a fresh client`() =
		runBlocking<Unit> {
			var arms = 0
			val client =
				FakeClient { method ->
					when {
						method == METHOD_ARM_JDWP && ++arms == 1 -> throw DeadObjectException()
						method == METHOD_ARM_JDWP -> armedReply()
						else -> throw DeadObjectException()
					}
				}

			val result = launcher(client).launch()

			assertThat(result).isEqualTo(Result.Attached)
			assertThat(events)
				.containsExactly(
					"acquire",
					METHOD_ARM_JDWP,
					"release",
					"acquire",
					METHOD_ARM_JDWP,
					METHOD_EXIT_PROCESS,
					"release",
					"start",
					"awaitAttach",
				).inOrder()
		}

	@Test
	fun `an arm call that keeps finding the process dead is made a bounded number of times`() =
		runBlocking<Unit> {
			val client = FakeClient { throw DeadObjectException() }

			val result = launcher(client, FakeVm(attachesOnConnect = false)).launch()

			assertThat(result).isEqualTo(Result.NotConnected)
			// Three fresh clients per start, and the maybe-armed start is retried once.
			assertThat(events.count { it == METHOD_ARM_JDWP }).isAtMost(8)
			assertThat(events.count { it == "start" }).isEqualTo(2)
		}

	@Test
	fun `cancelling after arming still starts the activity`() =
		runBlocking<Unit> {
			val armed = CompletableDeferred<Unit>()
			val release = CountDownLatch(1)
			val client =
				FakeClient { method ->
					if (method == METHOD_ARM_JDWP) {
						armed.complete(Unit)
						release.await()
						armedReply()
					} else {
						throw DeadObjectException()
					}
				}
			val job = launch { launcher(client).launch() }

			armed.await()
			val cancel = launch { job.cancelAndJoin() }
			release.countDown()
			cancel.join()

			assertThat(events).contains("start")
		}
}
