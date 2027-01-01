package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import org.appdevforall.codeonthego.viewmodel.ApkInstallationViewModel.SessionState
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * [ApkInstallationViewModel] must always release the installer callback that
 * [ApkInstallationViewModel.installApk] registered: the [PackageInstaller] belongs to the process
 * and outlives the view model, so a callback left behind keeps the view model alive (ADFA-5529).
 *
 * As on a device, the application and the activity each have their own [PackageInstaller] here,
 * and each of those keeps its own list of callbacks. Only the one the callback was registered
 * with can release it.
 */
@RunWith(RobolectricTestRunner::class)
class ApkInstallationViewModelDestroyTest {
	private val viewModel = ApkInstallationViewModel()

	/** The application context's installer: [ApkInstallationViewModel.installApk] registers here. */
	private val appInstaller = installer()

	/** The activity's installer: session lookups made with the activity go here. */
	private val activityInstaller = installer()

	private val appContext: Context =
		mockk {
			val packageManager = mockk<PackageManager> { every { packageInstaller } returns appInstaller }
			every { applicationContext } returns this
			every { this@mockk.packageManager } returns packageManager
		}

	private val activity: Context =
		mockk {
			val packageManager = mockk<PackageManager> { every { packageInstaller } returns activityInstaller }
			every { applicationContext } returns appContext
			every { this@mockk.packageManager } returns packageManager
		}

	private fun installer(): PackageInstaller =
		mockk {
			every { registerSessionCallback(any()) } just Runs
			every { unregisterSessionCallback(any()) } just Runs
			every { abandonSession(any()) } just Runs
			every { mySessions } returns emptyList()
		}

	private fun session(
		id: Int,
		active: Boolean,
	): PackageInstaller.SessionInfo =
		mockk {
			every { sessionId } returns id
			every { isActive } returns active
		}

	/** Sessions belong to the app, so both installers report the same ones. */
	private fun givenSessions(sessions: List<PackageInstaller.SessionInfo>) {
		every { appInstaller.mySessions } returns sessions
		every { activityInstaller.mySessions } returns sessions
	}

	/** Starts an install from the activity and returns the callback it registered. */
	private fun startInstall(): PackageInstaller.SessionCallback {
		val registered = mutableListOf<PackageInstaller.SessionCallback>()
		every { appInstaller.registerSessionCallback(capture(registered)) } just Runs
		viewModel.installApk(activity, File("absent.apk"), launchInDebugMode = false)
		return registered.single()
	}

	/** Whether any field of this object, inherited and synthetic ones included, holds [target]. */
	private fun Any.references(target: Any): Boolean =
		generateSequence<Class<*>>(javaClass) { it.superclass }
			.flatMap { it.declaredFields.asSequence() }
			.onEach { it.isAccessible = true }
			.any { it.get(this) === target }

	/** Ends the view model the way its activity does when it finishes for good. */
	private fun clearViewModel() {
		val store = ViewModelStore()
		val factory =
			object : ViewModelProvider.Factory {
				@Suppress("UNCHECKED_CAST")
				override fun <T : ViewModel> create(modelClass: Class<T>): T = viewModel as T
			}
		ViewModelProvider(store, factory)[ApkInstallationViewModel::class.java]
		store.clear()
	}

	@Test
	fun `clearing the view model unregisters the callback from the installer it was registered with`() {
		val callback = startInstall()

		viewModel.destroy(activity)
		clearViewModel()

		// installApk unregisters once itself, before it registers. The second one is the release.
		verify(exactly = 2) { appInstaller.unregisterSessionCallback(callback) }
	}

	@Test
	fun `clearing the view model leaves the callback without a reference to it`() {
		// The system holds an unregistered callback until its own process collects garbage. The
		// callback must not hold the view model for that long.
		val callback = startInstall()
		assertThat(callback.references(viewModel)).isTrue()

		clearViewModel()

		assertThat(callback.references(viewModel)).isFalse()
	}

	@Test
	fun `an event delivered after the view model is cleared is ignored`() {
		// Events are posted to the main thread, so one can still arrive after the unregister.
		val callback = startInstall()
		givenSessions(listOf(session(id = 7, active = true)))
		clearViewModel()

		callback.onCreated(7)
		callback.onProgressChanged(7, 0.5f)
		callback.onFinished(7, true)

		assertThat(viewModel.sessionState.value).isEqualTo(SessionState.Idle)
	}

	@Test
	fun `clearing a view model that never installed anything touches no installer`() {
		clearViewModel()

		verify(exactly = 0) { appInstaller.unregisterSessionCallback(any()) }
		verify(exactly = 0) { activityInstaller.unregisterSessionCallback(any()) }
	}

	@Test
	fun `clearing the view model survives an installer that fails to unregister`() {
		val callback = startInstall()
		every { appInstaller.unregisterSessionCallback(any()) } throws IllegalStateException("gone")

		clearViewModel()

		assertThat(callback.references(viewModel)).isFalse()
	}

	@Test
	fun `an install starting while the activity is recreated is still reported`() {
		// A theme or locale change destroys the activity but keeps the view model.
		val callback = startInstall()

		viewModel.destroy(activity)

		verify(exactly = 1) { appInstaller.unregisterSessionCallback(callback) }
		givenSessions(listOf(session(id = 7, active = true)))
		callback.onCreated(7)
		assertThat(viewModel.sessionState.value).isEqualTo(SessionState.InProgress(sessionId = 7, progress = 0))
	}

	@Test
	fun `destroy abandons a live session`() {
		viewModel.setSessionState(SessionState.InProgress(sessionId = 7, progress = 40))
		givenSessions(listOf(session(id = 7, active = true)))

		viewModel.destroy(activity)

		verify(exactly = 1) { activityInstaller.abandonSession(7) }
		assertThat(viewModel.sessionState.value).isEqualTo(SessionState.Idle)
	}

	@Test
	fun `destroy abandons nothing when there is no session left`() {
		viewModel.destroy(activity)

		verify(exactly = 0) { appInstaller.abandonSession(any()) }
		verify(exactly = 0) { activityInstaller.abandonSession(any()) }
	}
}
