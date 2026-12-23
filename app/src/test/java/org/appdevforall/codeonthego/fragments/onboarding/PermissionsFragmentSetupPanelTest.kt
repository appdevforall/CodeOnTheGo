package org.appdevforall.codeonthego.fragments.onboarding

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.viewmodel.InstallationState
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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

	private fun assertPanelReplacesPermissions() {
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

			val panel = activity.findViewById<View>(R.id.setup_progress)
			val button = activity.findViewById<View>(R.id.finish_installation_button)
			assertThat(panel.isVisible).isFalse()
			assertThat(button.isVisible).isTrue()

			setState(ViewModelProvider(activity)[InstallationViewModel::class.java], InstallationState.Installing())
			shadowOf(Looper.getMainLooper()).idle()
			assertThat(panel.isVisible).isTrue()
			assertThat(button.isVisible).isFalse()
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
