/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.editor.floating

import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.permission.OverlayPermission
import org.appdevforall.codeonthego.floating.service.FloatingTabService
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * ADFA-40: undocking a file saves it first, which suspends. If Instant Hide starts during that save,
 * its clean-up closes only the floating windows that exist then; a window floated afterwards would
 * show the editor above the disguise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = UndockDuringInstantHideTest.TestApp::class)
class UndockDuringInstantHideTest {
	open class TestApp : BaseApplication()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var panel: CodeEditorView

	@Before
	fun setUp() {
		SecurityPreferences.isHiddenStateActive = false
		mockkObject(OverlayPermission)
		every { OverlayPermission.canDrawOverlays(any()) } returns true
		mockkObject(FloatingTabService.Companion)
		every { FloatingTabService.ensureRunning(any()) } returns Unit
		val real = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity = spyk(real)
		// On the spy, Activity.getSystemService's super call comes back to the spy and recurses until
		// the stack overflows; the floating window's initial bounds need the display service.
		every { activity.getSystemService(any<String>()) } answers { real.getSystemService(firstArg<String>()) }
		panel = mockk(relaxed = true)
		every { panel.file } returns File("/tmp/adfa40/Main.kt")
		every { panel.isModified } returns false
		every { activity.getEditorAtIndex(0) } returns panel
		// The tab is still open after the save; there is no real tab to find.
		every { activity.findIndexOfEditor(panel) } returns 0
		every { activity.closeFile(any(), any()) } returns Unit
		// Injected by Koin, which this test does not start.
		every { activity.recentProjectRepository } returns mockk(relaxed = true)
	}

	@After
	fun tearDown() {
		DockingManager.windows.value.forEach { DockingManager.close(it.id) }
		SecurityPreferences.isHiddenStateActive = false
		unmockkAll()
	}

	@Test
	fun `a file whose save finishes after Instant Hide started is not floated`() {
		coEvery { activity.saveFileResult(any(), any()) } answers {
			// The hide starts while the save is in progress.
			SecurityPreferences.isHiddenStateActive = true
			true
		}

		IdeFloatingTabController(activity).undock(0)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(DockingManager.windows.value).isEmpty()
		verify(exactly = 0) { FloatingTabService.ensureRunning(any()) }
		verify(exactly = 0) { activity.closeFile(any(), any()) }
	}

	@Test
	fun `a file whose save finishes after Instant Wipe started is not floated`() {
		coEvery { activity.saveFileResult(any(), any()) } answers {
			// The wipe starts while the save is in progress; its last step clears the hidden flag with the
			// other settings.
			Neutralization.markNeutralized(activity)
			SecurityPreferences.isHiddenStateActive = false
			true
		}

		IdeFloatingTabController(activity).undock(0)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(DockingManager.windows.value).isEmpty()
		verify(exactly = 0) { FloatingTabService.ensureRunning(any()) }
	}

	@Test
	fun `a file saved while the IDE shows is floated`() {
		coEvery { activity.saveFileResult(any(), any()) } returns true

		IdeFloatingTabController(activity).undock(0)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(DockingManager.windows.value).hasSize(1)
		verify { FloatingTabService.ensureRunning(any()) }
	}
}
