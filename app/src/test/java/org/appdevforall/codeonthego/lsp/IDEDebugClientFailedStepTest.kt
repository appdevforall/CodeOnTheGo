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
import java.util.concurrent.TimeUnit

/** ADFA-7855: a step that fails leaves the app stopped, so the editor must still show where. */
@RunWith(RobolectricTestRunner::class)
@Config(application = IDEDebugClientFailedStepTest.TestApp::class)
class IDEDebugClientFailedStepTest {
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
		coEvery { adapter.step(any()) } returns StepResponse(StepResult.Failure("No thread is currently suspended"))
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
	fun `a step that fails shows the line of the stop again`() {
		val file = tempFolder.newFile("Main.java")
		client.onBreakpointHit(BreakpointHitEvent(app, "7", Location(Source("Main.java", file.path), 3)))
		waitUntil { client.breakpoints.highlightedLocation != null }

		client.stepOver()

		waitUntil { state.value == DebuggerConnectionState.AWAITING_BREAKPOINT && client.breakpoints.highlightedLocation != null }
		assertThat(client.breakpoints.highlightedLocation).isEqualTo(file.path to 3)
	}

	@Test
	fun `a step that fails after a pause shows no line of an earlier stop`() {
		val file = tempFolder.newFile("Main.java")
		client.onBreakpointHit(BreakpointHitEvent(app, "7", Location(Source("Main.java", file.path), 3)))
		waitUntil { client.breakpoints.highlightedLocation != null }
		state.value = DebuggerConnectionState.SUSPENDED

		client.stepOver()

		waitUntil { state.value == DebuggerConnectionState.SUSPENDED && client.breakpoints.highlightedLocation == null }
		repeat(20) { waitOnce() }
		assertThat(client.breakpoints.highlightedLocation).isNull()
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
