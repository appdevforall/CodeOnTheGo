package org.appdevforall.codeonthego.lsp

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.debug.DebugSession
import org.appdevforall.codeonthego.debug.TargetRuntimeMessages
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The end of the app before a debug launch, as the editor's debug client sees it (ADFA-7720). */
@RunWith(RobolectricTestRunner::class)
@Config(application = IDEDebugClientEndTest.TestApp::class)
class IDEDebugClientEndTest {
	open class TestApp : BaseApplication()

	private val adapter = mockk<IDebugAdapter>(relaxed = true)
	private val state = MutableStateFlow(DebuggerConnectionState.DETACHED)
	private val viewModel =
		mockk<DebuggerViewModel>(relaxed = true) {
			every { connectionState } returns state
			every { setConnectionState(any()) } answers { state.value = firstArg() }
		}
	private lateinit var client: IDEDebugClientImpl

	@Before
	fun setUp() {
		mockkObject(IProjectManager.Companion, DebugLauncher, TargetRuntimeMessages)
		every { IProjectManager.getInstance() } returns mockk(relaxed = true) { every { projectDir } returns File("/p") }
		client = IDEDebugClientImpl(viewModel)
	}

	@After
	fun tearDown() {
		client.unregister()
		unmockkAll()
	}

	@Test
	fun `an app that was ended is detached although no disconnect event comes, and the next one attaches`() {
		val dead = session()
		client.onAttach(dead)

		client.endVm()

		verify { adapter.endClient(dead) }
		// Android ends a frozen app that is called, so one that is no longer debugged is left alone.
		verify(exactly = 1) { TargetRuntimeMessages.forgetApp() }
		assertThat(state.value).isEqualTo(DebuggerConnectionState.DETACHED)

		val next = session()
		client.onAttach(next)
		assertThat(client.clientOrNull).isSameInstanceAs(next)
		assertThat(state.value).isEqualTo(DebuggerConnectionState.ATTACHED)
	}

	@Test
	fun `an app that goes only after the next one was launched leaves that launch alone`() {
		val launch = mockk<DebugSession>(relaxed = true) { every { onVmAttached() } returns true }
		val nextLaunch = mockk<DebugSession>(relaxed = true)
		val app = session()
		every { DebugLauncher.current } returns launch
		client.onAttach(app)

		every { DebugLauncher.current } returns nextLaunch
		client.onDisconnect(app)

		verify(exactly = 1) { launch.onVmDisconnected() }
		verify(exactly = 0) {
			nextLaunch.onVmDisconnected()
			TargetRuntimeMessages.forgetApp()
		}
	}

	@Test
	fun `the end of an app that an editor before this one attached is shown`() {
		// Its stops came to this editor.
		state.value = DebuggerConnectionState.AWAITING_BREAKPOINT

		client.onDisconnect(session())

		assertThat(state.value).isEqualTo(DebuggerConnectionState.DETACHED)
	}

	@Test
	fun `the end of an app that is not debugged leaves the debugged one alone`() {
		val refused = RemoteClient("other", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)
		client.onAttach(session())

		client.onDisconnect(refused)

		assertThat(state.value).isEqualTo(DebuggerConnectionState.ATTACHED)
		assertThat(client.clientOrNull).isNotNull()
	}

	@Test
	fun `a command wakes the app, also one that Restart has just let go of, but not one that could not be held`() {
		var failed = false
		every { DebugLauncher.current } returns
			mockk(relaxed = true) {
				every { onVmAttached() } returns true
				every { holdFailed } answers { failed }
			}
		client.onAttach(session())
		// Restart puts the next launch in place before it wakes the old app.
		every { DebugLauncher.current } returns mockk(relaxed = true)

		client.onCommand()
		verify(exactly = 1) { TargetRuntimeMessages.wakeApp() }

		failed = true
		client.onCommand()
		verify(exactly = 1) { TargetRuntimeMessages.wakeApp() }
	}

	/** Two sessions of one app have the same values. */
	private fun session() = RemoteClient("app", "1", RemoteClientCapabilities(true, true, true, true, true, true), adapter)
}
