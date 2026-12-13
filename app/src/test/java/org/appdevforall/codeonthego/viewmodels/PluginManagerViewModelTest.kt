package org.appdevforall.codeonthego.viewmodels

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.repositories.PluginRepository
import org.appdevforall.codeonthego.utils.ConnectivityObserver
import org.appdevforall.codeonthego.viewmodel.MainDispatcherRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

/** A fake [ConnectivityObserver] whose emissions are driven by [state], for tests that need to simulate a change over time. */
private class FakeConnectivityObserver(
	initialValue: Boolean,
) : ConnectivityObserver {
	val state = MutableStateFlow(initialValue)

	override fun observe() = state
}

/**
 * Covers only [PluginManagerViewModel.uiState]'s connectivity and offline-mode fields (ADFA-5646).
 * Install-source deletion is covered by [PluginManagerViewModelSourceDeleteTest].
 */
@RunWith(JUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PluginManagerViewModelTest {
	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	private val pluginRepository =
		mockk<PluginRepository> {
			// Keeps init{}'s loadPlugins() a no-op past this check, so the test doesn't need to
			// stub the rest of the load path - irrelevant to what's under test here.
			every { isPluginManagerAvailable() } returns false
		}

	private fun viewModel(
		connectivityObserver: ConnectivityObserver,
		offlineMode: Boolean = false,
	) = PluginManagerViewModel(
		pluginRepository = pluginRepository,
		contentResolver = mockk(relaxed = true),
		filesDir = File("/tmp"),
		connectivityObserver = connectivityObserver,
		isOfflineModeEnabled = { offlineMode },
	)

	@Test
	fun uiState_isOnline_reflectsConnectivityObserverOnInit() =
		runTest {
			val viewModel = viewModel(FakeConnectivityObserver(initialValue = false))
			advanceUntilIdle()

			assertThat(viewModel.uiState.value.isOnline).isFalse()
		}

	@Test
	fun uiState_isOnline_updatesWhenConnectivityChanges() =
		runTest {
			val connectivityObserver = FakeConnectivityObserver(initialValue = true)
			val viewModel = viewModel(connectivityObserver)
			advanceUntilIdle()
			assertThat(viewModel.uiState.value.isOnline).isTrue()

			connectivityObserver.state.value = false
			advanceUntilIdle()

			assertThat(viewModel.uiState.value.isOnline).isFalse()
		}

	@Test
	fun showDiscoverPlugins_whenOnlineAndNotInOfflineMode() =
		runTest {
			val viewModel = viewModel(FakeConnectivityObserver(initialValue = true), offlineMode = false)
			advanceUntilIdle()

			assertThat(viewModel.uiState.value.showDiscoverPlugins).isTrue()
		}

	@Test
	fun showDiscoverPlugins_hiddenInOfflineModeEvenWhenOnline() =
		runTest {
			val viewModel = viewModel(FakeConnectivityObserver(initialValue = true), offlineMode = true)
			advanceUntilIdle()

			assertThat(viewModel.uiState.value.showDiscoverPlugins).isFalse()
		}

	@Test
	fun showDiscoverPlugins_hiddenWhenOffline() =
		runTest {
			val viewModel = viewModel(FakeConnectivityObserver(initialValue = false), offlineMode = false)
			advanceUntilIdle()

			assertThat(viewModel.uiState.value.showDiscoverPlugins).isFalse()
		}
}
