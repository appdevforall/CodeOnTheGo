package org.appdevforall.codeonthego.actions.build

import android.app.Activity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.quickbuild.FakeBuildService
import org.appdevforall.codeonthego.quickbuild.QuickBuildGraphWarmUp
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildStatus
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Run and Debug install the same app, so neither may build while a debug launch is starting it (ADFA-7720). */
@RunWith(RobolectricTestRunner::class)
class RunDuringDebugLaunchTest {
	private val activity = mockk<EditorHandlerActivity>(relaxed = true)

	private val data = ActionData.create(activity)

	@Before
	fun launch() {
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		every { any<Activity>().flashError(any<Int>()) } just runs
		mockkObject(DebugLauncher)
		every { DebugLauncher.isLaunching } returns true
	}

	@After
	fun tearDown() {
		Lookup.getDefault().unregister(BuildService.KEY_BUILD_SERVICE)
		unmockkAll()
	}

	@Test
	fun `a build that runs can still be cancelled`() {
		val build = FakeBuildService(busyAtRead = { true }, userVisible = true)
		Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, build)

		runBlocking { QuickRunAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }

		assertThat(build.cancels).isEqualTo(1)
		verify(exactly = 0) { activity.flashError(R.string.debug_err_launch_running) }
	}

	@Test
	fun `Run and Debug are refused while a debug launch runs`() {
		for (action in listOf(
			QuickRunAction(ApplicationProvider.getApplicationContext(), 0),
			DebugAction(ApplicationProvider.getApplicationContext(), 0),
		)) {
			assertThat(runBlocking { action.execAction(data) }).isEqualTo(false)
		}

		verify(exactly = 2) { activity.flashError(R.string.debug_err_launch_running) }
	}

	@Test
	fun `the Quick Build button is refused while a debug launch runs`() {
		mockkObject(QuickBuildGraphWarmUp.INSTANCE)
		every { QuickBuildGraphWarmUp.INSTANCE.sessionManagerOrNull } returns
			mockk { every { status } returns MutableStateFlow<QuickBuildStatus>(QuickBuildStatus.UpToDate(3L, 900L)) }

		runBlocking { QuickBuildAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }

		verify(exactly = 1) { activity.flashError(R.string.debug_err_launch_running) }
	}
}
