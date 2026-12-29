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

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.floating.model.DockingEvent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * ADFA-4501: closing the project must leave no floating window behind. A docked plugin tab or file
 * panel is closed with the project; an undocked one is the same tab living in another window, and
 * used to keep running over other apps against a project that no longer exists.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = FloatingWindowProjectCloseTest.TestApp::class)
class FloatingWindowProjectCloseTest {
	open class TestApp : BaseApplication()

	private lateinit var controller: IdeFloatingTabController

	@Before
	fun setUp() {
		val activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		controller = IdeFloatingTabController(activity)
	}

	@After
	fun tearDown() {
		DockingManager.windows.value.forEach { DockingManager.close(it.id) }
	}

	@Test
	fun `closing the project tears down every floating window`() =
		runTest {
			DockingManager.undock(PluginTabDockableContent("keygen.tab", "Keystore Generator"), BOUNDS)
			DockingManager.undock(EditorPanelDockableContent(File("/tmp/adfa4501/Main.kt")) {}, BOUNDS)
			assertThat(DockingManager.windows.value).hasSize(2)

			controller.closeAll(save = false)

			assertThat(DockingManager.windows.value).isEmpty()
		}

	/**
	 * The teardown saves and releases file panels itself, according to the choice the user made in
	 * the close dialog. A [DockingEvent.Close] would hand the same panel to a listener that saves
	 * unconditionally, overriding "close without saving".
	 */
	@Test
	fun `teardown emits no docking event`() =
		runTest {
			val events = mutableListOf<DockingEvent>()
			backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
				DockingManager.events.collect(events::add)
			}
			DockingManager.undock(EditorPanelDockableContent(File("/tmp/adfa4501/Notes.md")) {}, BOUNDS)

			controller.closeAll(save = false)

			assertThat(events).isEmpty()
			assertThat(DockingManager.windows.value).isEmpty()
		}

	@Test
	fun `tearing down with no floating windows is a no-op`() =
		runTest {
			controller.closeAll(save = true)

			assertThat(DockingManager.windows.value).isEmpty()
		}

	@Test
	fun `save and close writes a modified panel out before releasing it`() =
		runTest {
			val panel = floatingPanel("/tmp/adfa4501/Main.kt", modified = true)
			coEvery { panel.save() } returns true
			DockingManager.undock(panel, BOUNDS)

			controller.closeAll(save = true)

			coVerifyOrder {
				panel.save()
				panel.release()
			}
			assertThat(DockingManager.windows.value).isEmpty()
		}

	/** "Close without saving" must reach the panel too, not just the docked editors. */
	@Test
	fun `close without saving discards a modified panel`() =
		runTest {
			val panel = floatingPanel("/tmp/adfa4501/Draft.kt", modified = true)
			DockingManager.undock(panel, BOUNDS)

			controller.closeAll(save = false)

			coVerify(exactly = 0) { panel.save() }
			verify { panel.release() }
			assertThat(DockingManager.windows.value).isEmpty()
		}

	/**
	 * A file that went away under its panel (deleted directory, revoked permission) makes
	 * `writeTo` throw. The project is closing: that must not crash the teardown, nor strand the
	 * windows queued behind the bad one - which is the very state this ticket exists to prevent.
	 */
	@Test
	fun `a panel whose save throws does not strand the windows behind it`() =
		runTest {
			val failing = floatingPanel("/tmp/adfa4501/Gone.kt", modified = true)
			coEvery { failing.save() } throws RuntimeException("parent directory deleted")
			val queued = floatingPanel("/tmp/adfa4501/Queued.kt", modified = false)
			DockingManager.undock(failing, BOUNDS)
			DockingManager.undock(queued, BOUNDS)

			controller.closeAll(save = true)

			assertThat(DockingManager.windows.value).isEmpty()
			verify { failing.release() }
			verify { queued.release() }
		}

	/**
	 * ADFA-7576: "Save and close" saves the floating panels before it commits the close. A panel
	 * that fails to save must keep its window and its edits, so the close can be aborted instead
	 * of discarding them with the project.
	 */
	@Test
	fun `a panel that fails to save before the close keeps its window and its edits`() =
		runTest {
			val failing = floatingPanel("/tmp/adfa7576/Gone.kt", modified = true)
			coEvery { failing.save() } returns false
			DockingManager.undock(failing, BOUNDS)

			val allSaved = controller.saveAll()

			assertThat(allSaved).isFalse()
			assertThat(DockingManager.windows.value.map { it.id }).containsExactly(failing.id)
			verify(exactly = 0) { failing.release() }
		}

	/** One failure must not stop the panels after it from being saved, nor save an unmodified one. */
	@Test
	fun `saving before the close attempts every modified panel`() =
		runTest {
			val throwing = floatingPanel("/tmp/adfa7576/Throws.kt", modified = true)
			coEvery { throwing.save() } throws RuntimeException("parent directory deleted")
			val saved = floatingPanel("/tmp/adfa7576/Saved.kt", modified = true)
			coEvery { saved.save() } returns true
			val unmodified = floatingPanel("/tmp/adfa7576/Clean.kt", modified = false)
			DockingManager.undock(throwing, BOUNDS)
			DockingManager.undock(saved, BOUNDS)
			DockingManager.undock(unmodified, BOUNDS)

			val allSaved = controller.saveAll()

			assertThat(allSaved).isFalse()
			coVerify { saved.save() }
			coVerify(exactly = 0) { unmodified.save() }
			assertThat(DockingManager.windows.value).hasSize(3)
		}

	@Test
	fun `saving before the close succeeds when every modified panel saves`() =
		runTest {
			val panel = floatingPanel("/tmp/adfa7576/Main.kt", modified = true)
			coEvery { panel.save() } returns true
			DockingManager.undock(panel, BOUNDS)
			DockingManager.undock(PluginTabDockableContent("keygen.tab", "Keystore Generator"), BOUNDS)

			assertThat(controller.saveAll()).isTrue()
			assertThat(DockingManager.windows.value).hasSize(2)
		}

	@Test
	fun `saved floating panels and plugin tabs leave nothing unsaved`() {
		DockingManager.undock(PluginTabDockableContent("keygen.tab", "Keystore Generator"), BOUNDS)
		DockingManager.undock(floatingPanel("/tmp/adfa2383/Saved.kt", modified = false), BOUNDS)

		assertThat(controller.hasUnsavedChanges()).isFalse()
	}

	@Test
	fun `a floating panel with edits is an unsaved change`() {
		DockingManager.undock(floatingPanel("/tmp/adfa2383/Saved.kt", modified = false), BOUNDS)
		DockingManager.undock(floatingPanel("/tmp/adfa2383/Draft.kt", modified = true), BOUNDS)

		assertThat(controller.hasUnsavedChanges()).isTrue()
	}

	private fun floatingPanel(
		path: String,
		modified: Boolean,
	): EditorPanelDockableContent =
		mockk<EditorPanelDockableContent>(relaxed = true).also { panel ->
			every { panel.id } returns path
			every { panel.title } returns File(path).name
			every { panel.isModified } returns modified
		}

	private companion object {
		private val BOUNDS = WindowBounds(x = 0, y = 0, width = 600, height = 400)
	}
}
