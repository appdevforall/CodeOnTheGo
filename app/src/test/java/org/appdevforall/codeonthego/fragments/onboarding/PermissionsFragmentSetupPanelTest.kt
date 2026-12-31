package org.appdevforall.codeonthego.fragments.onboarding

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.showErrorBar
import org.appdevforall.codeonthego.viewmodel.InstallationState
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** The onboarding slide has a different parent for its content in each of these layouts. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PermissionsFragmentSetupPanelTest {
	@After
	fun tearDown() {
		unmockkAll()
	}

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `phone in portrait`() = assertPanelReplacesPermissions()

	@Test
	@Config(qualifiers = "w720dp-h360dp-land")
	fun `phone in landscape`() = assertPanelReplacesPermissions()

	@Test
	@Config(qualifiers = "sw600dp-w600dp-h960dp-port")
	fun `tablet`() = assertPanelReplacesPermissions()

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `starting setup removes the error bar of the last attempt`() =
		withPermissionsSlide { activity, _ ->
			val errorBar = mockk<Flashbar>(relaxed = true)
			mockkStatic(Activity::showErrorBar)
			every { any<Activity>().showErrorBar(any()) } returns errorBar

			val slide = activity.supportFragmentManager.fragments.single() as PermissionsFragment
			slide.onUserIllegallyRequestedNextPage()
			shadowOf(Looper.getMainLooper()).idle()
			verify(exactly = 1) { any<Activity>().showErrorBar(activity.getString(R.string.msg_complete_ide_setup)) }
			verify(exactly = 0) { errorBar.dismiss() }

			setState(ViewModelProvider(activity)[InstallationViewModel::class.java], InstallationState.Installing())
			shadowOf(Looper.getMainLooper()).idle()
			verify(exactly = 1) { errorBar.dismiss() }
		}

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `a failure in the background is shown once when the user comes back`() =
		withPermissionsSlide { activity, controller ->
			mockkStatic(Activity::showErrorBar)
			every { any<Activity>().showErrorBar(any()) } returns mockk(relaxed = true)
			val viewModel = ViewModelProvider(activity)[InstallationViewModel::class.java]
			setState(viewModel, InstallationState.Installing())
			shadowOf(Looper.getMainLooper()).idle()

			controller.pause().stop()
			setState(viewModel, InstallationState.InstallationError("out of space"))
			shadowOf(Looper.getMainLooper()).idle()
			verify(exactly = 0) { any<Activity>().showErrorBar(any()) }

			repeat(2) {
				controller.restart().start().resume()
				shadowOf(Looper.getMainLooper()).idle()
				verify(exactly = 1) { any<Activity>().showErrorBar("out of space") }
				controller.pause().stop()
			}
		}

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `a retry that fails the same way in the background is shown again`() =
		withPermissionsSlide { activity, controller ->
			mockkStatic(Activity::showErrorBar)
			every { any<Activity>().showErrorBar(any()) } returns mockk(relaxed = true)
			val viewModel = ViewModelProvider(activity)[InstallationViewModel::class.java]

			failSetup(viewModel, activity)
			verify(exactly = 1) { any<Activity>().showErrorBar(any()) }

			controller.pause().stop()
			failSetup(viewModel, activity)
			controller.restart().start().resume()
			shadowOf(Looper.getMainLooper()).idle()
			verify(exactly = 2) { any<Activity>().showErrorBar(any()) }
		}

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `a dismissed failure stays dismissed when the screen is recreated`() = assertBarsAfterRecreation(dismissed = true, expected = 1)

	@Test
	@Config(qualifiers = "w360dp-h720dp-port")
	fun `a failure still on the screen is shown again when the screen is recreated`() =
		assertBarsAfterRecreation(dismissed = false, expected = 2)

	private fun assertBarsAfterRecreation(
		dismissed: Boolean,
		expected: Int,
	) = withPermissionsSlide { activity, controller ->
		val errorBar = mockk<Flashbar>(relaxed = true)
		every { errorBar.isShown() } returns !dismissed
		mockkStatic(Activity::showErrorBar)
		every { any<Activity>().showErrorBar(any()) } returns errorBar
		val viewModel = ViewModelProvider(activity)[InstallationViewModel::class.java]
		failSetup(viewModel, activity)

		controller.recreate()
		shadowOf(Looper.getMainLooper()).idle()

		verify(exactly = expected) { any<Activity>().showErrorBar(any()) }
	}

	/** Robolectric reports no free storage, so a real setup run fails at once, with the same message each time. */
	private fun failSetup(
		viewModel: InstallationViewModel,
		activity: Activity,
	) {
		viewModel.startIdeSetup(activity)
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (viewModel.state.value !is InstallationState.InstallationError && System.nanoTime() < deadline) {
			Thread.sleep(5)
			shadowOf(Looper.getMainLooper()).idle()
		}
		assertThat(viewModel.state.value).isInstanceOf(InstallationState.InstallationError::class.java)
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun assertPanelReplacesPermissions() =
		withPermissionsSlide { activity, _ ->
			val panel = activity.findViewById<View>(R.id.setup_progress)
			val button = activity.findViewById<View>(R.id.finish_installation_button)
			assertThat(panel.isVisible).isFalse()
			assertThat(button.isVisible).isTrue()

			setState(ViewModelProvider(activity)[InstallationViewModel::class.java], InstallationState.Installing())
			shadowOf(Looper.getMainLooper()).idle()
			assertThat(panel.isVisible).isTrue()
			assertThat(button.isVisible).isFalse()
		}

	private fun withPermissionsSlide(test: (FragmentActivity, ActivityController<FragmentActivity>) -> Unit) {
		mockkObject(PermissionsHelper)
		every { PermissionsHelper.getRequiredPermissions(any()) } returns emptyList()
		every { PermissionsHelper.areAllPermissionsGranted(any()) } returns true

		Robolectric.buildActivity(FragmentActivity::class.java).use { controller ->
			controller.get().setTheme(R.style.Theme_AndroidIDE)
			val activity = controller.setup().get()
			activity.supportFragmentManager
				.beginTransaction()
				.add(android.R.id.content, PermissionsFragment.newInstance(activity))
				.commitNow()
			shadowOf(Looper.getMainLooper()).idle()

			test(activity, controller)
		}
	}

	@Suppress("UNCHECKED_CAST")
	private fun setState(
		viewModel: InstallationViewModel,
		state: InstallationState,
	) {
		val field = InstallationViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
		(field.get(viewModel) as MutableStateFlow<InstallationState>).value = state
	}
}
