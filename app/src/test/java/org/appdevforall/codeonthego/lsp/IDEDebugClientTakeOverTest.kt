package org.appdevforall.codeonthego.lsp

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.debug.DebugSession
import org.appdevforall.codeonthego.debug.TargetRuntimeMessages
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.events.BreakpointHitEvent
import org.appdevforall.codeonthego.lsp.debug.events.StepEvent
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointResponse
import org.appdevforall.codeonthego.lsp.debug.model.Location
import org.appdevforall.codeonthego.lsp.debug.model.PositionalBreakpoint
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.debug.model.ThreadDescriptor
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfo
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.repositories.BreakpointRepository
import org.appdevforall.codeonthego.repositories.StoredBreakpointsType
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** A recreated editor's debug client takes over the app the last one attached to (ADFA-7758). */
@RunWith(RobolectricTestRunner::class)
@Config(application = IDEDebugClientTakeOverTest.TestApp::class)
class IDEDebugClientTakeOverTest {
	open class TestApp : BaseApplication()

	private val adapter = mockk<IDebugAdapter>(relaxed = true)
	private val app = RemoteClient("app", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)
	private val viewModel = mockk<DebuggerViewModel>(relaxed = true)
	private val state = MutableStateFlow(DebuggerConnectionState.DETACHED)
	private val stored = CompletableDeferred<StoredBreakpointsType>()
	private lateinit var client: IDEDebugClientImpl

	@Before
	fun setUp() {
		mockkObject(IProjectManager.Companion, BreakpointRepository, DebugLauncher)
		every { IProjectManager.getInstance() } returns mockk(relaxed = true) { every { projectDir } returns File("/p") }
		coEvery { BreakpointRepository.getStoredBreakpoints(any()) } coAnswers { stored.await() }
		every { DebugLauncher.currentPackage } returns "com.example"
		every { viewModel.debugeePackage } returns ""
		every { viewModel.connectionState } returns state
		every { viewModel.setConnectionState(any()) } answers { state.value = firstArg() }
		client = IDEDebugClientImpl(viewModel)
	}

	@After
	fun tearDown() {
		client.unregister()
		unmockkAll()
	}

	@Test
	fun givenAPausedApp_whenTakenOver_thenItShowsPausedAndStopAndRestartReachIt() {
		client.onTakeOver(app, DebugStop.ByUser)

		verify { viewModel.setConnectionState(DebuggerConnectionState.SUSPENDED) }
		verify { viewModel.debugeePackage = "com.example" }
		client.killVm()
		coVerify(timeout = 5_000) { adapter.killClient(app) }
	}

	@Test
	fun givenARunningApp_whenTakenOver_thenItShowsRunning() {
		client.onTakeOver(app, null)

		verify { viewModel.setConnectionState(DebuggerConnectionState.ATTACHED) }
	}

	@Test
	fun givenAnAppTakenOver_whenItGoes_thenItsLaunchEnds() {
		mockkObject(TargetRuntimeMessages)
		val launch = mockk<DebugSession>(relaxed = true)
		every { DebugLauncher.current } returns launch
		client.onTakeOver(app, null)

		client.onDisconnect(app)

		verify(exactly = 1) {
			launch.onVmDisconnected()
			TargetRuntimeMessages.forgetApp()
		}
	}

	@Test
	fun givenAnAppPausedAtABreakpoint_whenTakenOver_thenTheThreadThatStoppedIsSelected() {
		every { viewModel.connectionState } returns MutableStateFlow(DebuggerConnectionState.AWAITING_BREAKPOINT)
		val threads = listOf(thread("1"), thread("7"))
		coEvery { adapter.allThreads(any()) } returns ThreadListResponse(threads)

		client.onTakeOver(app, DebugStop.At("7", Location(Source("Main.java", "/p/Main.java"), 3)))

		verify { viewModel.setConnectionState(DebuggerConnectionState.AWAITING_BREAKPOINT) }
		coVerify(timeout = 5_000) { viewModel.setThreads(threads, 1, any()) }
	}

	@Test
	fun givenAStop_whenTheEditorIsRecreated_thenOnlyANewStopBringsItToTheFront() {
		val location = Location(Source("Main.java", "/p/Main.java"), 3)

		client.onTakeOver(app, DebugStop.At("7", location))
		assertThat(client.consumeNewStop()).isFalse()

		state.value = DebuggerConnectionState.ATTACHED
		client.onBreakpointHit(BreakpointHitEvent(app, "7", location))
		assertThat(client.consumeNewStop()).isTrue()
		assertThat(client.consumeNewStop()).isFalse()

		state.value = DebuggerConnectionState.ATTACHED
		client.onStep(StepEvent(app, "7", location))
		assertThat(client.consumeNewStop()).isTrue()
	}

	@Test
	fun givenAStepThatEndsOnABreakpoint_whenBothEventsCome_thenTheyAreOneNewStop() {
		val location = Location(Source("Main.java", "/p/Main.java"), 3)
		client.onTakeOver(app, null)

		client.onStep(StepEvent(app, "7", location))
		assertThat(client.consumeNewStop()).isTrue()
		client.onBreakpointHit(BreakpointHitEvent(app, "7", location))

		assertThat(client.consumeNewStop()).isFalse()
	}

	@Test
	fun givenAnAppTakenOver_whenTheStoredBreakpointsLoad_thenOnlyALaterChangeIsSent() {
		val sent = CopyOnWriteArrayList<List<Int>>()
		coEvery { adapter.setBreakpoints(any()) } coAnswers {
			sent += firstArg<BreakpointRequest>().breakpoints.map { (it as PositionalBreakpoint).line }
			BreakpointResponse(emptyList())
		}
		client.onTakeOver(app, null)

		stored.complete(listOf(PositionalBreakpoint(Source("Main.java", File("/p/Main.java").canonicalPath), 3)))
		client.toggleBreakpoint(File("/p/Main.java"), 9)

		coVerify(timeout = 5_000) { adapter.setBreakpoints(match { it.breakpoints.size == 2 }) }
		assertThat(sent).hasSize(1)
		assertThat(sent.single()).containsExactly(3, 9)
	}

	private fun thread(id: String): ThreadInfo {
		val info = ThreadDescriptor(id, "thread-$id", "main", ThreadState.entries.first())
		return mockk { coEvery { descriptor() } returns info }
	}
}
