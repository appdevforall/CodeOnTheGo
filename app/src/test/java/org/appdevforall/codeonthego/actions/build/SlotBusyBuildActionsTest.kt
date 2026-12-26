package org.appdevforall.codeonthego.actions.build

import android.app.Activity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.fragments.RunTasksDialogFragment
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.quickbuild.FakeBuildService
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfoLong
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/**
 * Run tasks and Sync project while Quick Build's eager prebuild holds the one Gradle slot.
 *
 * Both actions stay enabled for that internal build, because the user has no build running and a
 * greyed-out item gave no reason. A tap therefore reaches the action, and the service would refuse
 * a second build with a BUILD_IN_PROGRESS result, so the tap must flash the slot-busy message and
 * start nothing. Whether the flash is readable and the toolbar repaints is device-only.
 *
 * A tap whose save fails must do the same (ADFA-7011).
 */
@RunWith(RobolectricTestRunner::class)
class SlotBusyBuildActionsTest {
	private val activity = mockk<EditorHandlerActivity>(relaxed = true)
	private val data = ActionData.create(activity)

	@Before
	fun stubFlash() {
		mockkStatic(FLASHBAR_UTILS)
		every { any<Activity>().flashInfoLong(any<String>()) } just runs
		every { any<Activity>().flashError(any<Int>()) } just runs
		every { activity.getString(R.string.msg_build_slot_busy) } returns BUSY_TEXT
	}

	@After
	fun tearDown() {
		unmockkStatic(FLASHBAR_UTILS)
		Lookup.getDefault().unregister(BuildService.KEY_BUILD_SERVICE)
	}

	private fun slot(
		busy: Boolean,
		userVisible: Boolean,
	) = Lookup.getDefault().update(
		BuildService.KEY_BUILD_SERVICE,
		FakeBuildService(busyAtRead = { busy }, userVisible = userVisible),
	)

	@Test
	fun `an internal build leaves Run tasks and Sync project enabled`() {
		slot(busy = true, userVisible = false)

		val runTasks = RunTasksAction(ApplicationProvider.getApplicationContext(), 0).apply { prepare(data) }
		val sync = ProjectSyncAction(ApplicationProvider.getApplicationContext(), 0).apply { prepare(data) }

		assertThat(runTasks.enabled).isTrue()
		assertThat(sync.enabled).isTrue()
	}

	@Test
	fun `a build the user started still greys both out`() {
		slot(busy = true, userVisible = true)

		val runTasks = RunTasksAction(ApplicationProvider.getApplicationContext(), 0).apply { prepare(data) }
		val sync = ProjectSyncAction(ApplicationProvider.getApplicationContext(), 0).apply { prepare(data) }

		assertThat(runTasks.enabled).isFalse()
		assertThat(sync.enabled).isFalse()
	}

	@Test
	fun `Run tasks tapped while the slot is busy flashes why and opens no dialog`() {
		slot(busy = true, userVisible = false)
		val action = RunTasksAction(ApplicationProvider.getApplicationContext(), 0)

		val result = runBlocking { action.execAction(data) }

		assertThat(result).isNotInstanceOf(RunTasksDialogFragment::class.java)
		coVerify(exactly = 0) { activity.saveAll(any(), any(), any(), any()) }
		verify(exactly = 1) { activity.flashInfoLong(BUSY_TEXT) }
	}

	@Test
	fun `Sync project tapped while the slot is busy flashes why and starts no sync`() {
		slot(busy = true, userVisible = false)
		val action = ProjectSyncAction(ApplicationProvider.getApplicationContext(), 0)

		runBlocking { action.execAction(data) }

		verify(exactly = 0) { activity.initializeProject(any<Boolean>()) }
		verify(exactly = 1) { activity.flashInfoLong(BUSY_TEXT) }
	}

	@Test
	fun `with the slot free both taps go through and nothing is flashed`() {
		slot(busy = false, userVisible = false)

		val result =
			runBlocking { RunTasksAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }
		runBlocking { ProjectSyncAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }

		assertThat(result).isInstanceOf(RunTasksDialogFragment::class.java)
		verify(exactly = 1) { activity.initializeProject(forceSync = true) }
		verify(exactly = 0) { activity.flashInfoLong(any<String>()) }
	}

	@Test
	fun `a failed save says so and neither opens the tasks dialog nor starts a sync`() {
		slot(busy = false, userVisible = false)
		coEvery { activity.saveAll(any(), any(), any(), any()) } throws IOException("a.txt is a folder")

		val result =
			runBlocking { RunTasksAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }
		runBlocking { ProjectSyncAction(ApplicationProvider.getApplicationContext(), 0).execAction(data) }

		assertThat(result).isNotInstanceOf(RunTasksDialogFragment::class.java)
		verify(exactly = 0) { activity.initializeProject(any<Boolean>()) }
		verify(exactly = 2) { activity.flashError(R.string.save_failed) }
	}

	private companion object {
		const val FLASHBAR_UTILS = "org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt"
		const val BUSY_TEXT = "slot busy"
	}
}
