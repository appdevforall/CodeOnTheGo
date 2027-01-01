package org.appdevforall.codeonthego.debug

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long an app stays held, and which app is not held at all (ADFA-7225). */
@OptIn(ExperimentalCoroutinesApi::class)
class AppKeepAliveTest {
	private val phone = Phone()

	private class Phone : AppKeepAlive.System {
		val listening = mutableSetOf(PORT)
		val holds = mutableListOf<FakeHold>()
		var refuses = false
		var portCheckFails = false
		var keepsAwake = true

		override fun isListening(port: Int): Boolean {
			if (portCheckFails) throw IllegalArgumentException("no")
			return port in listening
		}

		override fun keepsAwake() = keepsAwake

		override fun hold(applicationId: String): AppKeepAlive.Hold? {
			if (refuses) throw SecurityException("no")
			return FakeHold(applicationId).also { holds += it }
		}

		/** The apps held now. */
		fun held() = holds.filter { it.closed == 0 }.map { it.applicationId }
	}

	private class FakeHold(
		val applicationId: String,
	) : AppKeepAlive.Hold {
		var alive = true
		var wakes = 0
		var closed = 0

		override fun wake(): Boolean {
			wakes++
			return alive
		}

		override fun close() {
			closed++
		}
	}

	private fun TestScope.keepAlive(settle: Duration = Duration.ZERO) =
		AppKeepAlive(backgroundScope, phone, lease = 60.seconds, settle = settle)

	private fun TestScope.use(
		keepAlive: AppKeepAlive,
		vararg apps: AppKeepAlive.App = arrayOf(APP),
	) {
		keepAlive.use(apps.toList())
		runCurrent()
	}

	@Test
	fun `an app in use stays held by one hold, and each use wakes it`() =
		runTest {
			val keepAlive = keepAlive()
			repeat(90) {
				use(keepAlive)
				advanceTimeBy(20.seconds)
				assertThat(phone.held()).containsExactly(ID)
			}
			assertThat(phone.holds).hasSize(1)
			assertThat(phone.holds.single().wakes).isEqualTo(90)
		}

	@Test
	fun `an app no longer in use is let go, and held again when it is used again`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			advanceTimeBy(59.seconds)
			assertThat(phone.held()).containsExactly(ID)
			advanceTimeBy(2.seconds)
			assertThat(phone.held()).isEmpty()
			assertThat(phone.holds.single().closed).isEqualTo(1)

			use(keepAlive)
			assertThat(phone.held()).containsExactly(ID)
		}

	@Test
	fun `each app has its own time`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive, APP, AppKeepAlive.App("com.example.other", PORT))
			assertThat(phone.held()).containsExactly(ID, "com.example.other")

			advanceTimeBy(40.seconds)
			use(keepAlive)
			advanceTimeBy(40.seconds)
			assertThat(phone.held()).containsExactly(ID)
		}

	@Test
	fun `an app that does not run is not started`() =
		runTest {
			phone.listening.clear()
			val keepAlive = keepAlive()
			use(keepAlive)
			assertThat(phone.holds).isEmpty()

			phone.listening += PORT
			use(keepAlive)
			assertThat(phone.held()).containsExactly(ID)
		}

	@Test
	fun `an app whose process ended is let go and not started again`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			phone.holds.single().alive = false
			phone.listening.clear()

			repeat(3) { use(keepAlive) }
			assertThat(phone.held()).isEmpty()
			assertThat(phone.holds).hasSize(1)
		}

	@Test
	fun `a new process of the app is held at once`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			phone.listening += PORT + 1
			use(keepAlive, AppKeepAlive.App(ID, PORT + 1))
			assertThat(phone.holds.map { it.closed }).containsExactly(1, 0).inOrder()
		}

	@Test
	fun `an app that cannot be held does no harm to the others`() =
		runTest {
			val keepAlive = keepAlive()
			phone.refuses = true
			use(keepAlive)
			phone.refuses = false
			use(keepAlive, APP, AppKeepAlive.App("com.example.other", PORT))
			assertThat(phone.held()).containsExactly(ID, "com.example.other")
		}

	@Test
	fun `a failing port check does not end Code on the Go, and the next use holds the app`() =
		runTest {
			val keepAlive = keepAlive()
			phone.portCheckFails = true
			use(keepAlive)
			assertThat(phone.holds).isEmpty()
			phone.portCheckFails = false
			use(keepAlive)
			assertThat(phone.held()).containsExactly(ID)
		}

	@Test
	fun `an app that Android may have frozen is not called, but stays held`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			phone.keepsAwake = false
			use(keepAlive)
			assertThat(phone.holds.single().wakes).isEqualTo(1)
			assertThat(phone.held()).containsExactly(ID)

			phone.keepsAwake = true
			use(keepAlive)
			assertThat(phone.holds.single().wakes).isEqualTo(2)
		}

	@Test
	fun `an app is held only once it has had time to start`() =
		runTest {
			val keepAlive = keepAlive(settle = 3.seconds)
			use(keepAlive)
			advanceTimeBy(2.seconds)
			use(keepAlive)
			assertThat(phone.holds).isEmpty()
			advanceTimeBy(2.seconds)
			assertThat(phone.held()).containsExactly(ID)
		}

	@Test
	fun `a new process that comes while the old one settles gets the whole time to start`() =
		runTest {
			val keepAlive = keepAlive(settle = 3.seconds)
			use(keepAlive)
			advanceTimeBy(2.seconds)
			phone.listening.clear()
			phone.listening += PORT + 1
			use(keepAlive, AppKeepAlive.App(ID, PORT + 1))
			advanceTimeBy(2.seconds)
			assertThat(phone.holds).isEmpty()
			advanceTimeBy(2.seconds)
			assertThat(phone.held()).containsExactly(ID)

			// Held for the new port: another use of it keeps the hold.
			use(keepAlive, AppKeepAlive.App(ID, PORT + 1))
			assertThat(phone.holds).hasSize(1)
		}

	@Test
	fun `an app that ends while it starts is not held, which would start it again`() =
		runTest {
			val keepAlive = keepAlive(settle = 3.seconds)
			use(keepAlive)
			advanceTimeBy(1.seconds)
			phone.listening.clear()
			advanceTimeBy(10.seconds)
			assertThat(phone.holds).isEmpty()
		}

	@Test
	fun `an app let go while it starts is never held`() =
		runTest {
			val keepAlive = keepAlive(settle = 3.seconds)
			use(keepAlive)
			advanceTimeBy(1.seconds)
			keepAlive.letGo()
			advanceTimeBy(10.seconds)
			assertThat(phone.holds).isEmpty()
		}

	@Test
	fun `letting go ends every hold at once, and a later use holds the app again`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive, APP, AppKeepAlive.App("com.example.other", PORT))
			assertThat(phone.held()).containsExactly(ID, "com.example.other")

			keepAlive.letGo()
			runCurrent()
			assertThat(phone.held()).isEmpty()

			use(keepAlive)
			assertThat(phone.held()).containsExactly(ID)
			advanceTimeBy(59.seconds)
			assertThat(phone.held()).containsExactly(ID)
			advanceTimeBy(2.seconds)
			assertThat(phone.held()).isEmpty()
			assertThat(phone.holds.map { it.closed }).containsExactly(1, 1, 1)
		}

	@Test
	fun `a use still waiting when everything is let go does not keep the app held`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			keepAlive.use(listOf(AppKeepAlive.App(ID, PORT + 1)))
			phone.listening += PORT + 1
			keepAlive.letGo()
			runCurrent()
			assertThat(phone.held()).isEmpty()
		}

	@Test
	fun `a use right after letting go holds the app`() =
		runTest {
			val keepAlive = keepAlive()
			use(keepAlive)
			keepAlive.letGo()
			use(keepAlive)
			assertThat(phone.held()).containsExactly(ID)
			keepAlive.letGo()
			runCurrent()
			assertThat(phone.held()).isEmpty()
		}

	@Test
	fun `an app that is paused and does not answer is let go when its time is up`() {
		val answer = CountDownLatch(1)
		val closed = CountDownLatch(1)
		val paused =
			object : AppKeepAlive.System {
				override fun isListening(port: Int) = true

				override fun keepsAwake() = true

				override fun hold(applicationId: String) =
					object : AppKeepAlive.Hold {
						override fun wake() = answer.await(30, TimeUnit.SECONDS)

						override fun close() = closed.countDown()
					}
			}
		val scope = CoroutineScope(Dispatchers.IO)
		try {
			AppKeepAlive(scope, paused, lease = 200.milliseconds, settle = Duration.ZERO).use(listOf(APP))
			assertThat(closed.await(10, TimeUnit.SECONDS)).isTrue()
		} finally {
			answer.countDown()
			scope.cancel()
		}
	}

	private companion object {
		const val ID = "com.example.app"
		const val PORT = 4711
		val APP = AppKeepAlive.App(ID, PORT)
	}
}
