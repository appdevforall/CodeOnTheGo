package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.viewmodel.ApkInstallationViewModel.SessionState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * ADFA-1685: an install that never reaches PackageInstaller sends no status broadcast, so the
 * view model is the only place that can report it; a committed session reports through that
 * broadcast instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ApkInstallationViewModelStartFailureTest {
	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	private val viewModel = ApkInstallationViewModel()

	private val installer =
		mockk<PackageInstaller> {
			every { unregisterSessionCallback(any()) } just Runs
			every { registerSessionCallback(any()) } just Runs
			every { mySessions } returns emptyList()
		}

	private val context: Context =
		mockk {
			val packageManager = mockk<PackageManager> { every { packageInstaller } returns installer }
			every { applicationContext } returns this
			every { this@mockk.packageManager } returns packageManager
		}

	private fun awaitState(expected: SessionState): SessionState =
		runBlocking { withTimeout(TIMEOUT_MS) { viewModel.sessionState.first { it == expected } } }

	@Test
	fun `an install that never starts is reported as failed to start`() {
		viewModel.installApk(context, File("absent.apk"), launchInDebugMode = false)

		assertThat(awaitState(SessionState.FailedToStart)).isEqualTo(SessionState.FailedToStart)
	}

	@Test
	fun `a failed start holds no session to reload`() {
		viewModel.installApk(context, File("absent.apk"), launchInDebugMode = false)
		awaitState(SessionState.FailedToStart)

		assertThat(viewModel.reloadStatus(context)).isEqualTo(-1)
	}

	private companion object {
		const val TIMEOUT_MS = 5_000L
	}
}
