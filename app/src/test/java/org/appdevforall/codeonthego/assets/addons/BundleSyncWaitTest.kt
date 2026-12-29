package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class BundleSyncWaitTest {
	private val state = MutableStateFlow(BundleSyncState.CHECKING)
	private val events = mutableListOf<String>()

	private suspend fun await(
		startTimeoutMs: Long = 1_000,
		loadTimeoutMs: Long = 1_000,
	) = awaitBundleSync(state, startTimeoutMs, loadTimeoutMs, { events += "show" }, { events += "hide" })

	/** Lets the waiting coroutine run until it suspends again. */
	private suspend fun settle() = repeat(10) { yield() }

	@Test
	fun `a sync shows the bar while it installs and ends the wait once plugins have loaded`() =
		runBlocking {
			val waiting = async { await() }
			state.value = BundleSyncState.SYNCING
			settle()
			assertThat(events).containsExactly("show")

			state.value = BundleSyncState.LOADING
			settle()
			assertThat(events).containsExactly("show", "hide").inOrder()
			assertThat(waiting.isCompleted).isFalse()

			state.value = BundleSyncState.IDLE
			withTimeout(1_000) { waiting.await() }
		}

	@Test
	fun `plugins that never finish loading take the bar down and stop the wait after its limit`() =
		runBlocking {
			val waiting = async { await(loadTimeoutMs = 100) }
			state.value = BundleSyncState.SYNCING
			settle()
			state.value = BundleSyncState.LOADING

			// Never IDLE, as when a plugin hangs in its own start-up.
			withTimeout(2_000) { waiting.await() }
			assertThat(events).containsExactly("show", "hide").inOrder()
		}

	@Test
	fun `no sync means no bar and no wait`() =
		runBlocking {
			state.value = BundleSyncState.IDLE

			withTimeout(1_000) { await() }
			assertThat(events).isEmpty()
		}

	@Test
	fun `a sync already over when the screen looks shows no bar but waits for loading`() =
		runBlocking {
			state.value = BundleSyncState.LOADING
			val waiting = async { await() }
			settle()
			assertThat(waiting.isCompleted).isFalse()

			state.value = BundleSyncState.IDLE
			withTimeout(1_000) { waiting.await() }
			assertThat(events).isEmpty()
		}

	@Test
	fun `a plugin system that never starts is not waited for past its limit`() =
		runBlocking {
			state.value = BundleSyncState.NOT_STARTED

			withTimeout(2_000) { await(startTimeoutMs = 100) }
			assertThat(events).isEmpty()
		}

	@Test
	fun `loading starts after a check or a sync, and leaves any other state alone`() {
		assertThat(BundleSyncState.CHECKING.afterSync()).isEqualTo(BundleSyncState.LOADING)
		assertThat(BundleSyncState.SYNCING.afterSync()).isEqualTo(BundleSyncState.LOADING)
		assertThat(BundleSyncState.NOT_STARTED.afterSync()).isEqualTo(BundleSyncState.NOT_STARTED)
		assertThat(BundleSyncState.IDLE.afterSync()).isEqualTo(BundleSyncState.IDLE)
	}

	@Test
	fun `a check that finds nothing to sync waits for loading, not idle`() {
		val startup = StartupSync()
		startup.begin()

		assertThat(startup.run(sync = { false }, onError = { throw it })).isFalse()
		assertThat(startup.state.value).isEqualTo(BundleSyncState.CHECKING)

		startup.loading()
		assertThat(startup.state.value).isEqualTo(BundleSyncState.LOADING)
	}

	@Test
	fun `a check that fails counts as no sync, hands on the error, and still waits for loading`() {
		val startup = StartupSync()
		val errors = mutableListOf<Exception>()
		startup.begin()

		assertThat(startup.run(sync = { throw IOException("disk full") }, onError = { errors += it })).isFalse()

		assertThat(errors.single()).hasMessageThat().isEqualTo("disk full")
		assertThat(startup.state.value).isEqualTo(BundleSyncState.CHECKING)
	}

	@Test
	fun `a sync stays SYNCING until loading starts, then ends at IDLE`() {
		val startup = StartupSync()
		startup.begin()

		val synced =
			startup.run(
				sync = {
					startup.syncing()
					true
				},
				onError = { throw it },
			)
		assertThat(synced).isTrue()
		assertThat(startup.state.value).isEqualTo(BundleSyncState.SYNCING)

		startup.loading()
		assertThat(startup.state.value).isEqualTo(BundleSyncState.LOADING)
		startup.end()
		assertThat(startup.state.value).isEqualTo(BundleSyncState.IDLE)
	}

	@Test
	fun `cancellation is not handed to onError`() {
		val startup = StartupSync()

		assertThrows(CancellationException::class.java) {
			startup.run(sync = { throw CancellationException("stop") }, onError = { throw AssertionError(it) })
		}
	}
}
