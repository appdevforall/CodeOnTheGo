package org.appdevforall.codeonthego.lsp

import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.events.BreakpointHitEvent
import org.appdevforall.codeonthego.lsp.debug.model.Location
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.debug.model.StepResponse
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.repositories.BreakpointRepository
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADFA-7855: the editor shows the app as running when a step starts, and as stopped when it does not. */
@RunWith(RobolectricTestRunner::class)
@Config(application = IDEDebugClientStepTest.TestApp::class)
class IDEDebugClientStepTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private val adapter = mockk<IDebugAdapter>(relaxed = true)
	private val app = RemoteClient("app", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)
	private val state = MutableStateFlow(DebuggerConnectionState.DETACHED)
	private val viewModel = mockk<DebuggerViewModel>(relaxed = true)
	private lateinit var client: IDEDebugClientImpl

	@Before
	fun setUp() {
		mockkObject(IProjectManager.Companion, BreakpointRepository)
		every { IProjectManager.getInstance() } returns mockk(relaxed = true) { every { projectDir } returns tempFolder.root }
		coEvery { BreakpointRepository.getStoredBreakpoints(any()) } returns emptyList()
		IDELanguageClientImpl.initialize(mockk(relaxed = true))
		every { viewModel.connectionState } returns state
		every { viewModel.setConnectionState(any()) } answers { state.value = firstArg() }
		client = IDEDebugClientImpl(viewModel)
		client.onAttach(app)
	}

	@After
	fun tearDown() {
		client.unregister()
		IDELanguageClientImpl.shutdown()
		unmockkAll()
	}

	@Test
	fun `a step that does not start leaves the app shown as stopped at its line`() {
		val file = stopAtLine3()
		val states = CopyOnWriteArrayList<DebuggerConnectionState>()
		every { viewModel.setConnectionState(any()) } answers { states += firstArg<DebuggerConnectionState>() }
		val asked = CountDownLatch(1)
		coEvery { adapter.step(any(), any()) } answers {
			asked.countDown()
			StepResponse(StepResult.Failure("The debugger still reads a variable"))
		}

		client.stepOver()

		assertThat(asked.await(10, TimeUnit.SECONDS)).isTrue()
		repeat(20) { waitOnce() }
		assertThat(states).isEmpty()
		assertThat(client.breakpoints.highlightedLocation).isEqualTo(file.path to 3)
	}

	@Test
	fun `a step that starts shows the app as running`() {
		stopAtLine3()
		coEvery { adapter.step(any(), any()) } answers {
			secondArg<() -> Unit>().invoke()
			StepResponse(StepResult.Success)
		}

		client.stepOver()

		waitUntil { state.value == DebuggerConnectionState.ATTACHED && client.breakpoints.highlightedLocation == null }
	}

	@Test
	fun `a step that starts and then fails shows the app as stopped again`() {
		stopAtLine3()
		val states = CopyOnWriteArrayList<DebuggerConnectionState>()
		every { viewModel.setConnectionState(any()) } answers {
			states += firstArg<DebuggerConnectionState>()
			state.value = firstArg()
		}
		coEvery { adapter.step(any(), any()) } answers {
			secondArg<() -> Unit>().invoke()
			throw IllegalStateException("The app cannot go on")
		}

		client.stepOver()

		waitUntil { states.size == 2 }
		assertThat(states)
			.containsExactly(DebuggerConnectionState.ATTACHED, DebuggerConnectionState.AWAITING_BREAKPOINT)
			.inOrder()
	}

	@Test
	fun `a step that does not start leaves a resume alone that came before it failed`() {
		stopAtLine3()
		val failNow = CountDownLatch(1)
		val failed = CountDownLatch(1)
		coEvery { adapter.resumeClient(any()) } returns true
		coEvery { adapter.step(any(), any()) } answers {
			failNow.await()
			failed.countDown()
			StepResponse(StepResult.Failure("The app went on"))
		}

		client.stepOver()
		client.resumeVm()
		failNow.countDown()

		assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue()
		repeat(20) { waitOnce() }
		assertThat(state.value).isEqualTo(DebuggerConnectionState.ATTACHED)
	}

	private fun stopAtLine3(): File {
		val file = tempFolder.newFile("Main.java")
		client.onBreakpointHit(BreakpointHitEvent(app, "7", Location(Source("Main.java", file.path), 3)))
		waitUntil { client.breakpoints.highlightedLocation != null }
		return file
	}

	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out: ${state.value}, ${client.breakpoints.highlightedLocation}" }
			waitOnce()
		}
	}

	private fun waitOnce() {
		shadowOf(Looper.getMainLooper()).idle()
		Thread.sleep(10)
	}
}
