package org.appdevforall.codeonthego.activities

import android.os.Looper
import android.view.View
import androidx.core.view.isVisible
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * With the JDK and the SDK in place, both onboarding checks must still hold the user in setup while
 * Gradle lacks a jar it links to (ADFA-7861): otherwise a failed setup passes for a finished one after
 * a restart.
 *
 * On a plain application: IDEApplication's start-up registers subscribers on the static EventBus, which
 * breaks later test classes in the same JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class SetupChecksGradleLinksTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val previousPrefix: File? = Environment.PREFIX
	private val previousHome: File? = Environment.ANDROID_HOME
	private val previousDists: File? = Environment.GRADLE_DISTS
	private lateinit var jar: File

	@Before
	fun setup() {
		Environment.PREFIX = temp.newFolder("prefix").also { File(it, "lib/jvm/jdk-17").mkdirs() }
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
		Environment.PREFIX = previousPrefix
		Environment.ANDROID_HOME = previousHome
		Environment.GRADLE_DISTS = previousDists
	}

	@Test
	fun `the setup screen's view model runs setup again, and knows why`() {
		val viewModel = InstallationViewModel()
		assertThat(runBlocking { viewModel.isSetupCompleteAsync() }).isFalse()
		assertThat(viewModel.isSetupComplete()).isFalse()
		assertThat(viewModel.isOnlyAGradleJarMissing.value).isTrue()

		jar.writeText("asm")
		assertThat(runBlocking { viewModel.isSetupCompleteAsync() }).isTrue()
		assertThat(viewModel.isSetupComplete()).isTrue()
		assertThat(viewModel.isOnlyAGradleJarMissing.value).isFalse()
	}

	@Test
	fun `a first install does not blame a missing jar`() {
		File(Environment.PREFIX, "lib/jvm/jdk-17").delete()
		every { IJdkDistributionProvider.getInstance().installedDistributions } returns emptyList()
		val viewModel = InstallationViewModel()

		assertThat(runBlocking { viewModel.isSetupCompleteAsync() }).isFalse()
		assertThat(viewModel.isOnlyAGradleJarMissing.value).isFalse()
	}

	@Test
	fun `onboarding does not move on to the main screen`() {
		val activity = Robolectric.buildActivity(OnboardingActivity::class.java).get()
		assertThat(runBlocking { activity.tryNavigateToMainIfSetupIsCompleted() }).isFalse()

		jar.writeText("asm")
		assertThat(runBlocking { activity.tryNavigateToMainIfSetupIsCompleted() }).isTrue()
	}

	@Test
	fun `onboarding shows its pages once the check, off the main thread, finds the setup incomplete`() {
		val checkedOnMain = CopyOnWriteArrayList<Boolean>()
		every { IJdkDistributionProvider.getInstance().installedDistributions } answers {
			checkedOnMain += Looper.getMainLooper().isCurrentThread
			listOf(mockk())
		}
		mockkObject(IDEBuildConfigProvider)
		every { IDEBuildConfigProvider.getInstance() } returns mockk(relaxed = true) { every { supportsCpuAbi() } returns true }
		val activity = Robolectric.buildActivity(OnboardingActivity::class.java).create().get()
		val content = activity.findViewById<View>(android.R.id.content)
		assertThat(content.isVisible).isFalse()

		val deadline = System.currentTimeMillis() + 5_000
		while (!content.isVisible && System.currentTimeMillis() < deadline) {
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}

		assertThat(content.isVisible).isTrue()
		assertThat(activity.isFinishing).isFalse()
		assertThat(checkedOnMain).isNotEmpty()
		assertThat(checkedOnMain).doesNotContain(true)
	}
}
