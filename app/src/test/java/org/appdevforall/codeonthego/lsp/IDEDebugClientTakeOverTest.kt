package org.appdevforall.codeonthego.lsp

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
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
}
