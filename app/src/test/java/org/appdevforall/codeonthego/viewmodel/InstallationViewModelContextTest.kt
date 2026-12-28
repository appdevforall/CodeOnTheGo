package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.assets.AssetsInstallationHelper
import org.appdevforall.codeonthego.assets.AssetsInstallerProgressConsumer
import org.junit.After
import org.junit.Rule
import org.junit.Test

/**
 * The setup outlives the onboarding screen that starts it, and the bundled add-on install parses
 * APKs on an IO thread whose package parser keeps the caller's PackageManager in a ThreadLocal.
 * Handing the screen's context to that work leaked OnboardingActivity (LeakCanary, Android 15).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InstallationViewModelContextTest {
	@get:Rule
	val mainDispatcherRule = MainDispatcherRule(StandardTestDispatcher())

	private val screenContext: Context = mockk(relaxed = true)
	private val appContext: Context = mockk(relaxed = true)
	private val setupContext: Context = mockk(relaxed = true)

	// The screen's configuration carries the in-app language, which below Android 13 only activities have.
	private val screenConfiguration: Configuration = mockk()

	@After
	fun tearDown() {
		unmockkAll()
	}

	@Test
	fun `setup work gets an application-based context with the screen's configuration`() {
		every { screenContext.applicationContext } returns appContext
		every { screenContext.resources.configuration } returns screenConfiguration
		// Any other configuration gets the relaxed mock's default context, which the checks below reject.
		every { appContext.createConfigurationContext(screenConfiguration) } returns setupContext

		mockkStatic(SystemClock::class)
		every { SystemClock.elapsedRealtime() } returns 0L

		val startedWith = mutableListOf<Context>()
		val viewModel =
			spyk(
				InstallationViewModel(
					ioDispatcher = mainDispatcherRule.testDispatcher,
					startBundledPlugins = { startedWith += it },
				),
			)
		val checkedWith = mutableListOf<Context>()
		coEvery { viewModel.checkStorageAndNotify(capture(checkedWith)) } returns true
		every { viewModel["checkToolsIsInstalled"]() } returns false

		mockkObject(IJdkDistributionProvider)
		every { IJdkDistributionProvider.getInstance() } returns mockk(relaxed = true)

		val installedWith = mutableListOf<Context>()
		mockkObject(AssetsInstallationHelper)
		coEvery {
			AssetsInstallationHelper.install(capture(installedWith), any<AssetsInstallerProgressConsumer>())
		} returns AssetsInstallationHelper.Result.Success

		viewModel.startIdeSetup(screenContext)
		mainDispatcherRule.testDispatcher.scheduler.advanceUntilIdle()

		assertThat(viewModel.state.value).isEqualTo(InstallationState.InstallationComplete)
		assertThat(checkedWith).containsExactly(setupContext)
		assertThat(installedWith).containsExactly(setupContext)
		assertThat(startedWith).containsExactly(setupContext)
	}
}
