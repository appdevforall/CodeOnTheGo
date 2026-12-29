package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.os.SystemClock
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.assets.AssetsInstallationHelper
import org.appdevforall.codeonthego.assets.AssetsInstallerProgressConsumer
import org.appdevforall.codeonthego.assets.SetupMarker
import org.appdevforall.codeonthego.models.JdkDistribution
import org.appdevforall.codeonthego.models.StorageInfo
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADFA-977: after a failed install (e.g. missing assets zip), pressing "Finish installation"
 * again must leave the stale InstallationError at once. PermissionsFragment waits for the next
 * Complete/Error with state.first {}, so a lingering error ends that wait immediately: no
 * progress shown, and no navigation when the retry succeeds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InstallationViewModelRetryTest {
	// Standard, not Unconfined: queued work runs only when advanced, so the assertion sees the
	// state startIdeSetup() leaves behind on return. The same dispatcher stands in for IO, so the
	// whole first attempt drains in one advanceUntilIdle().
	@get:Rule
	val mainDispatcherRule = MainDispatcherRule(StandardTestDispatcher())

	@get:Rule
	val tempFolder = TemporaryFolder()

	private val ctx: Context = mockk(relaxed = true)
	private val previousRoot = Environment.ROOT
	private val previousAndroidHome = Environment.ANDROID_HOME

	@After
	fun tearDown() {
		unmockkAll()
		Environment.ROOT = previousRoot
		Environment.ANDROID_HOME = previousAndroidHome
	}

	@Test
	fun `setup runs again when the app was closed during it although the tools are found`() =
		runTest(mainDispatcherRule.testDispatcher) {
			Environment.ROOT = tempFolder.root
			Environment.ANDROID_HOME = tempFolder.newFolder("android-sdk")
			SetupMarker.create()
			mockkObject(IJdkDistributionProvider.Companion)
			every { IJdkDistributionProvider.getInstance() } returns
				mockk(relaxed = true) {
					every { installedDistributions } returns listOf(JdkDistribution("21", "/jdk"))
				}
			val viewModel = spyk(InstallationViewModel(ioDispatcher = mainDispatcherRule.testDispatcher))
			every { viewModel["getStorageInfo"](any<Context>()) } returns StorageInfo(false, 0L, 0L)

			mockkStatic(SystemClock::class)
			every { SystemClock.elapsedRealtime() } returns 0L

			mockkObject(AssetsInstallationHelper)
			coEvery {
				AssetsInstallationHelper.install(any(), any<AssetsInstallerProgressConsumer>())
			} coAnswers {
				SetupMarker.delete()
				AssetsInstallationHelper.Result.Success
			}

			assertThat(viewModel.isSetupCompleteAsync()).isFalse()
			viewModel.startIdeSetup(ctx)
			advanceUntilIdle()

			coVerify(exactly = 1) {
				AssetsInstallationHelper.install(any(), any<AssetsInstallerProgressConsumer>())
			}
			assertThat(viewModel.isSetupCompleteAsync()).isTrue()
		}

	@Test
	fun `retry after a failed install replaces the stale error before returning`() =
		run {
			val viewModel = spyk(InstallationViewModel(ioDispatcher = mainDispatcherRule.testDispatcher))
			coEvery { viewModel.lowStorageMessage(any()) } returns null
			every { viewModel["checkToolsIsInstalled"]() } returns false

			mockkStatic(SystemClock::class)
			every { SystemClock.elapsedRealtime() } returns 0L

			mockkObject(AssetsInstallationHelper)
			coEvery {
				AssetsInstallationHelper.install(any(), any<AssetsInstallerProgressConsumer>())
			} returns AssetsInstallationHelper.Result.Failure(null, "missing", shouldReportToGlitchTip = false)

			viewModel.startIdeSetup(ctx)
			mainDispatcherRule.testDispatcher.scheduler.advanceUntilIdle()
			assertThat(viewModel.state.value).isInstanceOf(InstallationState.InstallationError::class.java)

			// Not advanced again: the retry's coroutine stays queued, isolating what startIdeSetup()
			// itself set before returning.
			viewModel.startIdeSetup(ctx)

			assertThat(viewModel.state.value).isInstanceOf(InstallationState.Installing::class.java)
		}

	@Test
	fun `retry after a failed install runs setup again although the tools look installed`() =
		runTest(mainDispatcherRule.testDispatcher) {
			val viewModel = spyk(InstallationViewModel(ioDispatcher = mainDispatcherRule.testDispatcher))
			coEvery { viewModel.lowStorageMessage(any()) } returns null
			// The provider's list goes stale when the failure deletes the JDK it had found.
			every { viewModel["checkToolsIsInstalled"]() } returns false andThen true

			mockkStatic(SystemClock::class)
			every { SystemClock.elapsedRealtime() } returns 0L

			mockkObject(AssetsInstallationHelper)
			coEvery {
				AssetsInstallationHelper.install(any(), any<AssetsInstallerProgressConsumer>())
			} returns AssetsInstallationHelper.Result.Failure(null, "failed", shouldReportToGlitchTip = false)

			viewModel.startIdeSetup(ctx)
			advanceUntilIdle()

			assertThat(viewModel.isSetupUnfinished).isTrue()
			assertThat(viewModel.isSetupCompleteAsync()).isFalse()

			viewModel.startIdeSetup(ctx)
			advanceUntilIdle()

			coVerify(exactly = 2) {
				AssetsInstallationHelper.install(any(), any<AssetsInstallerProgressConsumer>())
			}
		}

	@Test
	fun `too little storage leaves its message in the state`() =
		runTest(mainDispatcherRule.testDispatcher) {
			val viewModel = spyk(InstallationViewModel(ioDispatcher = mainDispatcherRule.testDispatcher))
			coEvery { viewModel.lowStorageMessage(any()) } returns "2 GB more needed"

			mockkStatic(SystemClock::class)
			every { SystemClock.elapsedRealtime() } returns 0L

			viewModel.startIdeSetup(ctx)
			advanceUntilIdle()

			assertThat(viewModel.state.value).isEqualTo(InstallationState.InstallationError("2 GB more needed"))
		}
}
