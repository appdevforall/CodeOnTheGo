package org.appdevforall.codeonthego.debug

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.debug.DebugSession.EndReply
import org.appdevforall.codeonthego.debug.DebugSession.Failure
import org.appdevforall.codeonthego.debug.DebugSession.Result
import org.appdevforall.codeonthego.debug.DebugSession.State
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DebugSessionTest {
	private val events = Collections.synchronizedList(mutableListOf<String>())

	private class FakeHold : AutoCloseable {
		@Volatile
		var closed = 0

		override fun close() {
			closed++
		}
	}

	private inner class FakeApp(
		private val uid: Int? = APP_UID,
		private val end: suspend () -> EndReply = { EndReply.GONE },
		private val hold: () -> AutoCloseable? = { FakeHold() },
	) : DebugSession.App {
		val holds = Collections.synchronizedList(mutableListOf<AutoCloseable>())

		override fun uid() = uid

		override suspend fun end(): EndReply {
			events += "end"
			return end.invoke()
		}

		override fun hold(): AutoCloseable? = hold.invoke()?.also { holds += it }
	}

	private val fast =
		DebugSession.Timeouts(oldVm = 300.milliseconds, end = 300.milliseconds, connect = 300.milliseconds, hold = 200.milliseconds)

	/** The app of a normal launch: it asks for the port as it starts, and its VM connects. */
	private fun asksAndConnects(session: DebugSession) {
		val answer = session.answerFor(APP_UID)
		events += "port:${answer?.port}"
		assertThat(session.expects(setOf(checkNotNull(answer).code))).isTrue()
		session.onVmAttached()
	}

	private fun session(
		app: DebugSession.App = FakeApp(),
		port: Int = PORT,
		started: Boolean = true,
		wake: () -> Unit = {},
		endVm: () -> Unit = {},
		onStart: (DebugSession) -> Unit = ::asksAndConnects,
	): DebugSession {
		lateinit var session: DebugSession
		session =
			DebugSession(
				app = app,
				listenPort = { port },
				replacePrevious = { events += "replace" },
				wakeForMessages = {
					events += "wake"
					wake()
				},
				endVm = {
					events += "endVm"
					endVm()
				},
				startActivity = {
					events += "start"
					if (started) onStart(session)
					started
				},
				timeouts = fast,
			)
		return session
	}

	private fun launch(session: DebugSession) = runBlocking { session.launch() }

	@Test
	fun `a launch ends the app and its old VM, starts it once and tells it the port`() {
		val session = session()

		assertThat(launch(session)).isEqualTo(Result.Attached)
		assertThat(events).containsExactly("replace", "wake", "end", "endVm", "start", "port:$PORT").inOrder()
		assertThat(session.state).isEqualTo(State.ATTACHED)
	}

	@Test
	fun `nobody gets the port, and no VM is accepted, before the old process is gone`() {
		lateinit var session: DebugSession
		var answer: DebugSession.Answer? = null
		var accepted: Boolean? = null
		val app =
			FakeApp(end = {
				answer = session.answerFor(APP_UID)
				accepted = session.onVmAttached()
				EndReply.GONE
			})
		session = session(app)

		assertThat(launch(session)).isEqualTo(Result.Attached)
		assertThat(answer).isNull()
		assertThat(accepted).isFalse()
	}

	@Test
	fun `only the launched app gets the port, and only until its VM is attached`() {
		val answers = mutableListOf<Int?>()
		val session =
			session(onStart = {
				answers += it.answerFor(APP_UID + 1)?.port
				answers += it.answerFor(-1)?.port
				answers += it.answerFor(APP_UID)?.port
				it.onVmAttached()
				answers += it.answerFor(APP_UID)?.port
			})

		launch(session)
		session.onVmDisconnected()
		answers += session.answerFor(APP_UID)?.port

		assertThat(answers).containsExactly(null, null, PORT, null, null).inOrder()
	}

	@Test
	fun `only a VM with the code of this launch is expected, and only while it waits`() {
		val codes = mutableListOf<Long>()
		val expected = mutableListOf<Boolean>()
		val launches =
			List(2) {
				session(onStart = {
					codes += checkNotNull(it.answerFor(APP_UID)).code
					expected += it.expects(emptySet())
					expected += it.expects(setOf(0L, codes.last() + 1))
					// Quick Build loads the gate twice, and only one copy has the code.
					expected += it.expects(setOf(0L, codes.last()))
					it.onVmAttached()
					expected += it.expects(setOf(codes.last()))
				})
			}
		launches.forEach { launch(it) }

		assertThat(expected).containsExactly(false, false, true, false, false, false, true, false).inOrder()
		assertThat(codes.toSet()).hasSize(2)
	}

	@Test
	fun `an app without the runtime cannot be reached and nothing is touched`() {
		val session = session(FakeApp(uid = null))

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
		assertThat(events).isEmpty()
	}

	@Test
	fun `without a listener nothing is touched, and the session before goes on`() {
		val session = session(port = -1)

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
		assertThat(events).isEmpty()
	}

	@Test
	fun `a call to the old VM that hangs or fails does not stop the launch`() {
		val gate = CountDownLatch(1)

		assertThat(launch(session(wake = { gate.await(5, TimeUnit.SECONDS) }))).isEqualTo(Result.Attached)
		assertThat(launch(session(wake = { error("dead VM") }))).isEqualTo(Result.Attached)
		assertThat(launch(session(endVm = { gate.await(5, TimeUnit.SECONDS) }))).isEqualTo(Result.Attached)
		assertThat(launch(session(endVm = { error("dead VM") }))).isEqualTo(Result.Attached)
		gate.countDown()
	}

	@Test
	fun `an app that does not answer is ended by the debugger, and asked again`() {
		val ended = AtomicBoolean()
		val app = FakeApp(end = { if (ended.get()) EndReply.GONE else awaitCancellation() })

		assertThat(launch(session(app, endVm = { ended.set(true) }))).isEqualTo(Result.Attached)
		assertThat(events).containsExactly("replace", "wake", "end", "endVm", "end", "start", "port:$PORT").inOrder()
	}

	@Test
	fun `an app that does not end is not started again`() {
		val session = session(FakeApp(end = { awaitCancellation() }))

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.DID_NOT_STOP))
		assertThat(events).doesNotContain("start")
		assertThat(session.answerFor(APP_UID)).isNull()
	}

	@Test
	fun `an app built by another CoGo cannot be reached`() {
		val session = session(FakeApp(end = { EndReply.REFUSED }))

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.COULD_NOT_REACH))
		assertThat(events).doesNotContain("start")
	}

	@Test
	fun `a failed activity start ends the launch`() {
		val session = session(started = false)

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.START_FAILED))
		assertThat(session.answerFor(APP_UID)).isNull()
	}

	@Test
	fun `a launch that breaks lets no VM attach later`() {
		val session = session(app = FakeApp(end = { throw IllegalStateException("broken") }))

		assertThrows(IllegalStateException::class.java) { runBlocking { session.launch() } }

		assertThat(session.state).isEqualTo(State.ENDED)
		assertThat(session.onVmAttached()).isFalse()
	}

	@Test
	fun `no connect in time is not connected, and a VM that comes later is refused and not held`() {
		val app = FakeApp()
		val session = session(app, onStart = {})

		assertThat(launch(session)).isEqualTo(Result.Failed(Failure.NOT_CONNECTED))
		assertThat(session.state).isEqualTo(State.ENDED)
		assertThat(session.answerFor(APP_UID)).isNull()
		assertThat(session.onVmAttached()).isFalse()
		Thread.sleep(100)
		assertThat(app.holds).isEmpty()
	}

	@Test
	fun `a second VM is refused`() {
		val session = session()
		launch(session)

		assertThat(session.onVmAttached()).isFalse()
		assertThat(session.state).isEqualTo(State.ATTACHED)
	}

	@Test
	fun `the process is held while attached and let go when the VM disconnects`() {
		val hold = FakeHold()
		val app = FakeApp(hold = { hold })
		val session = session(app)

		launch(session)
		waitFor { app.holds.firstOrNull() }
		assertThat(hold.closed).isEqualTo(0)

		session.onVmDisconnected()

		// The keep-alive thread may still be storing it; it then closes it itself.
		waitFor { hold.closed.takeIf { it > 0 } }
		assertThat(hold.closed).isEqualTo(1)
		assertThat(session.state).isEqualTo(State.ENDED)
	}

	@Test
	fun `a session knows that its app could not be held`() {
		for ((hold, failed) in listOf(FakeHold() to false, null to true)) {
			val app = FakeApp(hold = { hold })
			val session = session(app)

			launch(session)

			if (hold == null) waitFor { true.takeIf { session.holdFailed } } else waitFor { app.holds.firstOrNull() }
			assertThat(session.holdFailed).isEqualTo(failed)
		}
	}

	@Test
	fun `a hold that comes after the session ended is let go at once`() {
		val asked = CountDownLatch(1)
		val gate = CountDownLatch(1)
		val hold = FakeHold()
		val session =
			session(
				FakeApp(hold = {
					asked.countDown()
					gate.await(5, TimeUnit.SECONDS)
					hold
				}),
			)

		launch(session)
		assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue()
		session.end()
		gate.countDown()

		waitFor { hold.closed.takeIf { it > 0 } }
		assertThat(hold.closed).isEqualTo(1)
	}

	@Test
	fun `an app that dies right after it attached is not held, or Android would start it again`() {
		val app = FakeApp()
		val session = session(app)

		launch(session)
		session.onVmDisconnected()

		Thread.sleep(500)
		assertThat(app.holds).isEmpty()
	}

	private fun <T : Any> waitFor(read: () -> T?): T {
		val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
		while (System.nanoTime() < deadline) {
			read()?.let { return it }
			Thread.sleep(10)
		}
		error("timed out")
	}

	private companion object {
		const val APP_UID = 10123
		const val PORT = 4711
	}
}
