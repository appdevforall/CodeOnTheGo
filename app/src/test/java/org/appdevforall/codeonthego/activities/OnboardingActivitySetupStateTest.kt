package org.appdevforall.codeonthego.activities

import android.app.Activity
import android.os.Looper
import android.view.View
import androidx.lifecycle.ViewModelProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.assets.SetupMarker
import org.appdevforall.codeonthego.fragments.onboarding.PermissionsFragment
import org.appdevforall.codeonthego.models.JdkDistribution
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.showErrorBar
import org.appdevforall.codeonthego.viewmodel.InstallationState
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The JDK and the SDK are in place minutes before setup ends, so in every test here they are found
 * and all permissions are granted. Only the setup state may keep the user on this screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class, sdk = [34])
class OnboardingActivitySetupStateTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private val previousAndroidHome = Environment.ANDROID_HOME
	private val previousRoot = Environment.ROOT

	@Before
	fun setUp() {
		Environment.ANDROID_HOME = tempFolder.newFolder("android-sdk")
		Environment.ROOT = tempFolder.root

		val provider = mockk<IJdkDistributionProvider>(relaxed = true)
		every { provider.installedDistributions } returns listOf(JdkDistribution("21", "/jdk"))
		mockkObject(IJdkDistributionProvider.Companion)
		every { IJdkDistributionProvider.getInstance() } returns provider

		// The real one reads the ABI from an installed APK.
		mockkObject(IDEBuildConfigProvider.Companion)
		every { IDEBuildConfigProvider.getInstance() } returns mockk(relaxed = true)

		mockkObject(PermissionsHelper)
		every { PermissionsHelper.getRequiredPermissions(any()) } returns emptyList()
		every { PermissionsHelper.areAllPermissionsGranted(any()) } returns true

		// The real one asks the activity for its display, which a Robolectric activity does not have.
		mockkStatic(Activity::showErrorBar)
		every { any<Activity>().showErrorBar(any()) } returns mockk(relaxed = true)
	}

	@After
	fun tearDown() {
		unmockkAll()
		Environment.ANDROID_HOME = previousAndroidHome
		Environment.ROOT = previousRoot
	}

	@Test
	fun `stays while setup runs`() = assertStaysOnPermissionsSlide(InstallationState.Installing())

	@Test
	fun `stays after setup failed`() = assertStaysOnPermissionsSlide(InstallationState.InstallationError("failed"))

	// A new process knows nothing of the setup that Android cut short, except for the marker.
	@Test
	fun `stays when the app was closed during setup`() {
		SetupMarker.create()
		assertStaysOnPermissionsSlide(InstallationState.InstallationPending)
	}

	@Test
	fun `opens the main screen on a later launch`() = assertOpensMainScreen(InstallationState.InstallationPending)

	@Test
	fun `opens the main screen once setup is complete`() = assertOpensMainScreen(InstallationState.InstallationComplete)

	private fun assertOpensMainScreen(state: InstallationState) =
		withActivity(state) { controller ->
			// Not setup(): Android does not start an activity that finished in onCreate.
			val activity = controller.create().get()
			idle()

			assertThat(shadowOf(activity).nextStartedActivity?.component?.className).isEqualTo(MainActivity::class.java.name)
			assertThat(activity.isFinishing).isTrue()
		}

	private fun assertStaysOnPermissionsSlide(state: InstallationState) =
		withActivity(state) { controller ->
			val activity = controller.create().get()
			assertThat(activity.isFinishing).isFalse()

			controller
				.start()
				.postCreate(null)
				.resume()
				.visible()
			idle()
			assertThat(activity.tryNavigateToMainIfSetupIsCompleted()).isFalse()
			assertThat(activity.isFinishing).isFalse()
			assertThat(shadowOf(activity).nextStartedActivity).isNull()

			activity.findViewById<View>(R.id.next).performClick()
			idle()
			// The pager creates every slide up front but resumes only the selected one.
			assertThat(activity.supportFragmentManager.fragments.single { it.isResumed }).isInstanceOf(PermissionsFragment::class.java)
			assertThat(activity.isFinishing).isFalse()
			assertThat(shadowOf(activity).nextStartedActivity).isNull()
		}

	/** Sets [state] before `onCreate`, as when the screen is recreated during setup. */
	private fun withActivity(
		state: InstallationState,
		test: (ActivityController<OnboardingActivity>) -> Unit,
	) {
		val controller = Robolectric.buildActivity(OnboardingActivity::class.java)
		setState(ViewModelProvider(controller.get())[InstallationViewModel::class.java], state)
		test(controller)
	}

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	@Suppress("UNCHECKED_CAST")
	private fun setState(
		viewModel: InstallationViewModel,
		state: InstallationState,
	) {
		val field = InstallationViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
		(field.get(viewModel) as MutableStateFlow<InstallationState>).value = state
	}
}
