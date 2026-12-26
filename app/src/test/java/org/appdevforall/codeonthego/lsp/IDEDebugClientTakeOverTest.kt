package org.appdevforall.codeonthego.lsp

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.events.BreakpointHitEvent
import org.appdevforall.codeonthego.lsp.debug.events.StepEvent
import org.appdevforall.codeonthego.lsp.debug.model.Location
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.lsp.debug.model.ThreadDescriptor
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfo
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.repositories.BreakpointRepository
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A recreated editor's debug client takes over the app the last one attached to (ADFA-7758). */
@RunWith(RobolectricTestRunner::class)
@Config(application = IDEDebugClientTakeOverTest.TestApp::class)
class IDEDebugClientTakeOverTest {
	open class TestApp : BaseApplication()

	private val adapter = mockk<IDebugAdapter>(relaxed = true)
	private val app = RemoteClient("app", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)
	private val viewModel = mockk<DebuggerViewModel>(relaxed = true)
	private lateinit var client: IDEDebugClientImpl

	@Before
	fun setUp() {
		mockkObject(IProjectManager.Companion, BreakpointRepository, DebugLauncher)
		every { IProjectManager.getInstance() } returns mockk(relaxed = true) { every { projectDir } returns File("/p") }
		coEvery { BreakpointRepository.getStoredBreakpoints(any()) } returns emptyList()
		every { DebugLauncher.currentPackage } returns "com.example"
		every { viewModel.debugeePackage } returns ""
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
	fun givenAnAppPausedAtABreakpoint_whenTakenOver_thenTheThreadThatStoppedIsSelected() {
		every { viewModel.connectionState } returns MutableStateFlow(DebuggerConnectionState.AWAITING_BREAKPOINT)
		val threads = listOf(thread("1"), thread("7"))
		coEvery { adapter.allThreads(any()) } returns ThreadListResponse(threads)

		client.onTakeOver(app, DebugStop.At("7", Location(Source("Main.java", "/p/Main.java"), 3)))

		verify { viewModel.setConnectionState(DebuggerConnectionState.AWAITING_BREAKPOINT) }
		coVerify(timeout = 5_000) { viewModel.setThreads(threads, 1, any()) }
	}

	@Test
	fun givenAStopTakenOver_whenTheAppStopsAgain_thenOnlyTheNewStopBringsTheEditorToTheFront() {
		val location = Location(Source("Main.java", "/p/Main.java"), 3)

		client.onTakeOver(app, DebugStop.At("7", location))
		assertThat(client.isStopTakenOver).isTrue()

		client.onBreakpointHit(BreakpointHitEvent(app, "7", location))
		assertThat(client.isStopTakenOver).isFalse()

		client.onTakeOver(app, DebugStop.At("7", location))
		client.onStep(StepEvent(app, "7", location))
		assertThat(client.isStopTakenOver).isFalse()
	}

	private fun thread(id: String): ThreadInfo {
		val info = ThreadDescriptor(id, "thread-$id", "main", ThreadState.entries.first())
		return mockk { coEvery { descriptor() } returns info }
	}
}
