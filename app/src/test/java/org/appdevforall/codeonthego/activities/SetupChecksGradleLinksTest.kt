package org.appdevforall.codeonthego.activities

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * With the JDK and the SDK in place, both onboarding checks must still hold the user in setup while
 * Gradle lacks a jar it links to (ADFA-7861): otherwise a failed setup passes for a finished one after
 * a restart.
 */
@RunWith(RobolectricTestRunner::class)
class SetupChecksGradleLinksTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val previousHome: File? = Environment.ANDROID_HOME
	private val previousDists: File? = Environment.GRADLE_DISTS
	private lateinit var jar: File

	@Before
	fun setup() {
		Environment.ANDROID_HOME = temp.newFolder("android-sdk")
		Environment.GRADLE_DISTS = temp.newFolder("gradle-dists")
		jar = File(gradleHome(), "lib/asm.jar").apply { parentFile!!.mkdirs() }
		File(gradleHome(), GRADLE_LINKED_JARS_FILE).writeText("lib/asm.jar asm.jar ${"0".repeat(64)}")

		mockkObject(IJdkDistributionProvider)
		every { IJdkDistributionProvider.getInstance() } returns
			mockk(relaxed = true) { every { installedDistributions } returns listOf(mockk()) }
		mockkObject(PermissionsHelper)
		every { PermissionsHelper.areAllPermissionsGranted(any()) } returns true
	}

	@After
	fun tearDown() {
		unmockkAll()
		Environment.ANDROID_HOME = previousHome
		Environment.GRADLE_DISTS = previousDists
	}

	@Test
	fun `the setup screen's view model runs setup again`() {
		val viewModel = InstallationViewModel()
		assertThat(viewModel.isSetupComplete()).isFalse()

		jar.writeText("asm")
		assertThat(viewModel.isSetupComplete()).isTrue()
	}

	@Test
	fun `onboarding does not move on to the main screen`() {
		val activity = Robolectric.buildActivity(OnboardingActivity::class.java).get()
		assertThat(activity.tryNavigateToMainIfSetupIsCompleted()).isFalse()

		jar.writeText("asm")
		assertThat(activity.tryNavigateToMainIfSetupIsCompleted()).isTrue()
	}
}
