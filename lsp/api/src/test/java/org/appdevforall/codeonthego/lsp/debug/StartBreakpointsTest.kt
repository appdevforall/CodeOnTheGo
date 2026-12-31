package org.appdevforall.codeonthego.lsp.debug

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointResponse
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListResponse
import org.junit.After
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class StartBreakpointsTest {
	private val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
	private val scope =
		CoroutineScope(
			SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught += e },
		)

	@After
	fun tearDown() {
		scope.cancel()
	}

	@Test
	fun `releases the VM only after the breakpoints are set`() {
		val adapter = FakeAdapter { BreakpointResponse.EMPTY }

		runBlocking { scope.launchStartBreakpoints(adapter.client) { emptyList() }.join() }

		assertThat(adapter.callsUntilRelease()).containsExactly("setBreakpoints", "releaseStart").inOrder()
		assertThat(uncaught).isEmpty()
	}

	@Test
	fun `releases the VM when setting breakpoints throws`() {
		val adapter = FakeAdapter { throw IllegalStateException("no VM") }

		runBlocking { scope.launchStartBreakpoints(adapter.client) { emptyList() }.join() }

		assertThat(adapter.callsUntilRelease()).containsExactly("setBreakpoints", "releaseStart").inOrder()
		assertThat(uncaught).isEmpty()
	}

	@Test
	fun `releases the VM when setting breakpoints does not return in time`() {
		val never = CompletableDeferred<BreakpointResponse>()
		val adapter = FakeAdapter { never.await() }

		runBlocking {
			withTimeout(5.seconds) {
				scope.launchStartBreakpoints(adapter.client, timeout = 50.milliseconds) { emptyList() }.join()
			}
		}

		assertThat(adapter.callsUntilRelease()).containsExactly("setBreakpoints", "releaseStart").inOrder()
		never.cancel()
	}

	@Test
	fun `releases the VM when the job is cancelled while setting breakpoints`() {
		val entered = CompletableDeferred<Unit>()
		val never = CompletableDeferred<BreakpointResponse>()
		val adapter =
			FakeAdapter {
				entered.complete(Unit)
				never.await()
			}

		runBlocking {
			val job = scope.launchStartBreakpoints(adapter.client) { emptyList() }
			entered.await()
			job.cancel()
			job.join()
		}

		assertThat(adapter.callsUntilRelease()).containsExactly("setBreakpoints", "releaseStart").inOrder()
		never.cancel()
	}

	@Test
	fun `releases the VM when the scope was cancelled before the job started`() {
		val adapter = FakeAdapter { BreakpointResponse.EMPTY }
		scope.cancel()

		runBlocking { scope.launchStartBreakpoints(adapter.client) { emptyList() }.join() }

		assertThat(adapter.callsUntilRelease()).containsExactly("releaseStart")
	}

	private class FakeAdapter(
		private val onSetBreakpoints: suspend () -> BreakpointResponse,
	) : IDebugAdapter {
		private val calls = Collections.synchronizedList(mutableListOf<String>())
		private val released = CountDownLatch(1)

		/** The release comes from the job's completion handler, which can run a moment after join has returned. */
		fun callsUntilRelease(): List<String> {
			released.await(5, TimeUnit.SECONDS)
			return calls
		}

		val client =
			RemoteClient(
				name = "app",
				version = "1",
				capabilities = RemoteClientCapabilities(true, true, true, true, true, true),
				adapter = this,
			)

		override val isReady = true

		override suspend fun setBreakpoints(request: BreakpointRequest): BreakpointResponse {
			calls += "setBreakpoints"
			return onSetBreakpoints()
		}

		override fun releaseStart(client: RemoteClient) {
			calls += "releaseStart"
			released.countDown()
		}

		override suspend fun connectDebugClient(client: IDebugClient) = error("unused")

		override suspend fun connectedRemoteClients(): Set<RemoteClient> = error("unused")

		override suspend fun suspendClient(client: RemoteClient): Boolean = error("unused")

		override suspend fun resumeClient(client: RemoteClient): Boolean = error("unused")

		override suspend fun killClient(client: RemoteClient): Boolean = error("unused")

		override suspend fun step(request: StepRequestParams): StepResponse = error("unused")

		override suspend fun threadInfo(request: ThreadInfoRequestParams): ThreadInfoResponse = error("unused")

		override suspend fun allThreads(request: ThreadListRequestParams): ThreadListResponse = error("unused")
	}
}
