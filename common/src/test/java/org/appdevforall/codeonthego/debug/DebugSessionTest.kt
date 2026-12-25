package org.appdevforall.codeonthego.debug

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.debug.DebugSession.ArmReply
import org.appdevforall.codeonthego.debug.DebugSession.ExitReply
import org.appdevforall.codeonthego.debug.DebugSession.Failure
import org.appdevforall.codeonthego.debug.DebugSession.Result
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DebugSessionTest {
	private val events = Collections.synchronizedList(mutableListOf<String>())

	private inner class FakeClient(
		private val armReply: () -> ArmReply,
		private val exitReply: () -> ExitReply = { ExitReply.DIED },
	) : DebugSession.Client {
		@Volatile
		var released = 0

		override fun arm(port: Int): ArmReply {
			events += "arm:$port"
			return armReply()
		}

		override fun exit(): ExitReply {
			events += "exit"
			return exitReply()
		}

		override fun release() {
			released++
		}
	}

	private inner class FakeRuntime(
		vararg clients: () -> DebugSession.Client?,
		private val declared: Boolean = true,
	) : DebugSession.Runtime {
		private val queue = ArrayDeque(clients.toList())
		val handed = Collections.synchronizedList(mutableListOf<DebugSession.Client>())

		override fun acquire(): DebugSession.Client? {
			events += "acquire"
			val next = if (queue.size > 1) queue.removeFirst() else queue.first()
			return next()?.also { handed += it }
		}

		override fun isDeclared() = declared
	}

	private val fast =
		DebugSession.Timeouts(arm = 300.milliseconds, exit = 300.milliseconds, connect = 300.milliseconds)

	private fun session(
		runtime: DebugSession.Runtime,
		started: Boolean = true,
		lowMemory: Boolean = false,
		dispose: () -> Unit = {},
		onStart: (DebugSession) -> Unit = { it.onVmAttached() },
		abandoned: DebugSession.AbandonedCall = DebugSession.AbandonedCall(),
	): DebugSession {
		lateinit var session: DebugSession
		session =
			DebugSession(
				runtime = runtime,
				listenPort = { 4711 },
				disposeVm = {
					events += "dispose"
					dispose()
				},
				startActivity = {
					events += "start"
					if (started) onStart(session)
					started
				},
				isLowMemory = { lowMemory },
				timeouts = fast,
				abandoned = abandoned,
			)
		return session
	}

	private fun armed() = FakeClient({ ArmReply.ARMED })

	@Test
	fun `an armed app that exits and connects is attached, disposing the old VM before the arm`() {
		val runtime = FakeRuntime({ armed() })
		val session = session(runtime)

		val result = runBlocking { session.launch() }

		assertThat(result).isEqualTo(Result.Attached)
		assertThat(events.take(5)).containsExactly("dispose", "acquire", "arm:4711", "exit", "start").inOrder()
		assertThat(session.state).isEqualTo(DebugSession.State.ATTACHED)
	}

	@Test
	fun `a dispose that hangs does not stop the arm, nor the next launch`() {
		val gate = CountDownLatch(1)
		val session = session(FakeRuntime({ armed() }), dispose = { gate.await(5, TimeUnit.SECONDS) })

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Attached)
		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Attached)
		gate.countDown()
	}

	@Test
	fun `a refused arm cannot reach the app and starts nothing`() {
		val session = session(FakeRuntime({ FakeClient({ ArmReply.REFUSED }) }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
		assertThat(events).doesNotContain("start")
	}

	@Test
	fun `an arm that did not write the marker cannot reach the app`() {
		val session = session(FakeRuntime({ FakeClient({ ArmReply.NOT_ARMED }) }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
	}

	@Test
	fun `an app without the provider cannot be reached`() {
		val session = session(FakeRuntime({ null }, declared = false))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
	}

	@Test
	fun `a provider that does not publish twice stopped while starting`() {
		val session = session(FakeRuntime({ null }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.STOPPED_WHILE_STARTING))
		assertThat(events.count { it == "acquire" }).isEqualTo(2)
	}

	@Test
	fun `a provider that does not publish once is armed again`() {
		val session = session(FakeRuntime({ null }, { armed() }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Attached)
	}

	@Test
	fun `a process that dies under the arm twice stopped while starting`() {
		val session = session(FakeRuntime({ FakeClient({ ArmReply.DIED }) }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.STOPPED_WHILE_STARTING))
		assertThat(events.count { it.startsWith("arm") }).isEqualTo(2)
	}

	@Test
	fun `a process that dies under the arm once is armed again with a new client`() {
		val runtime = FakeRuntime({ FakeClient({ ArmReply.DIED }) }, { armed() })
		val session = session(runtime)

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Attached)
		assertThat((runtime.handed[0] as FakeClient).released).isEqualTo(1)
	}

	@Test
	fun `an exit that replies instead of dying did not stop the app`() {
		val session = session(FakeRuntime({ FakeClient({ ArmReply.ARMED }, { ExitReply.OTHER }) }))

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.DID_NOT_STOP))
		assertThat(events).doesNotContain("start")
	}

	@Test
	fun `a failed activity start ends the launch`() {
		val session = session(FakeRuntime({ armed() }), started = false)

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.START_FAILED))
	}

	@Test
	fun `no connect in time is not connected`() {
		val session = session(FakeRuntime({ armed() }), onStart = {})

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.NOT_CONNECTED))
		assertThat(session.state).isEqualTo(DebugSession.State.ENDED)
	}

	@Test
	fun `a VM that connects after the launch failed is refused and not held`() {
		val session = session(FakeRuntime({ armed() }), onStart = {})
		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.NOT_CONNECTED))
		val acquiresBefore = events.count { it == "acquire" }

		assertThat(session.onVmAttached()).isFalse()
		Thread.sleep(100)
		assertThat(events.count { it == "acquire" }).isEqualTo(acquiresBefore)
	}

	@Test
	fun `low memory stops before anything is called`() {
		val session = session(FakeRuntime({ armed() }), lowMemory = true)

		assertThat(runBlocking { session.launch() }).isEqualTo(Result.Failed(Failure.LOW_MEMORY))
		assertThat(events).isEmpty()
	}

	@Test
	fun `a VM that connects while arming is refused, one that connects after the start is kept`() {
		lateinit var session: DebugSession
		var duringArm: Boolean? = null
		val runtime =
			FakeRuntime({
				FakeClient({
					duringArm = session.onVmAttached()
					ArmReply.ARMED
				})
			})
		session = session(runtime)

		val result = runBlocking { session.launch() }

		assertThat(duringArm).isFalse()
		assertThat(result).isEqualTo(Result.Attached)
	}

	@Test
	fun `an arm that hangs did not stop the app, and the next launch waits for it`() {
		val gate = CountDownLatch(1)
		val runtime =
			FakeRuntime({
				FakeClient({
					gate.await(5, TimeUnit.SECONDS)
					ArmReply.ARMED
				})
			})
		// Each launch builds a new session, as DebugLauncher does; only the abandoned call is shared.
		val abandoned = DebugSession.AbandonedCall()

		assertThat(runBlocking { session(runtime, abandoned = abandoned).launch() }).isEqualTo(Result.Failed(Failure.DID_NOT_STOP))

		// Still hanging: the next launch makes no call and gives up after the arm timeout.
		val armsBefore = events.count { it.startsWith("arm") }
		assertThat(runBlocking { session(runtime, abandoned = abandoned).launch() }).isEqualTo(Result.Failed(Failure.DID_NOT_STOP))
		assertThat(events.count { it.startsWith("arm") }).isEqualTo(armsBefore)

		// Once it returns, the next launch goes ahead.
		val next =
			runBlocking {
				val launch = async { session(runtime, abandoned = abandoned).launch() }
				delay(50)
				gate.countDown()
				launch.await()
			}
		assertThat(next).isEqualTo(Result.Attached)
	}

	@Test
	fun `the keep-alive is held while attached and released when the VM disconnects`() {
		val runtime = FakeRuntime({ armed() })
		val session = session(runtime)

		runBlocking { session.launch() }
		val keepAlive = waitFor { runtime.handed.getOrNull(1) as FakeClient? }
		assertThat(keepAlive.released).isEqualTo(0)

		session.onVmDisconnected()

		// The keep-alive thread may still be storing the client; it then releases it itself.
		waitFor { keepAlive.released.takeIf { it > 0 } }
		assertThat(keepAlive.released).isEqualTo(1)
		assertThat(session.state).isEqualTo(DebugSession.State.ENDED)
	}

	@Test
	fun `a keep-alive acquired after the session ended is released at once`() {
		val gate = CountDownLatch(1)
		val late = armed()
		val runtime =
			FakeRuntime({ armed() }, {
				gate.await(5, TimeUnit.SECONDS)
				late
			})
		val session = session(runtime)

		runBlocking { session.launch() }
		session.end()
		gate.countDown()

		waitFor { late.released.takeIf { it > 0 } }
		assertThat(late.released).isEqualTo(1)
	}

	private fun <T : Any> waitFor(read: () -> T?): T {
		val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
		while (System.nanoTime() < deadline) {
			read()?.let { return it }
			Thread.sleep(10)
		}
		error("timed out")
	}
}
