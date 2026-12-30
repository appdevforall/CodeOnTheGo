package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import android.view.View
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.job
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies tab closing and current file synchronization (ADFA-7144).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorCloseTabTest.TestApp::class)
class EditorCloseTabTest {
	open class TestApp : BaseApplication()

	class TestActivity : EditorHandlerActivity() {
		// An exception in a tab update cancels this job.
		val updates get() = editorActivityScope.coroutineContext.job
	}

	private lateinit var activity: TestActivity
	private lateinit var binding: ActivityEditorBinding

	private val fileA = File("/tmp/test/A.kt")
	private val fileB = File("/tmp/test/B.kt")
	private val fileC = File("/tmp/test/C.kt")

	@Before
	fun setUp() {
		activity = Robolectric.buildActivity(TestActivity::class.java).get()
		val activityBinding = mockk<ActivityEditorBinding>(relaxed = true)
		val contentBinding = ContentEditorBinding.inflate(activity.layoutInflater)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(activityBinding, contentBinding)
		activity._binding = activityBinding
		binding = activityBinding
		binding.content.tabs.addOnTabSelectedListener(activity)
	}

	private fun addFileTab(file: File): CodeEditorView {
		val editor = mockk<CodeEditorView>(relaxed = true)
		every { editor.parent } returns null
		every { editor.file } returns file
		every { editor.isModified } returns false

		activity.editorViewModel.addFile(file)
		binding.content.editorContainer.addView(editor)

		val tab =
			binding.content.tabs
				.newTab()
				.apply { text = file.name }
		binding.content.tabs.addTab(tab)
		return editor
	}

	@Suppress("UNCHECKED_CAST")
	private fun addPluginTab(pluginId: String) {
		val pluginIndicesField =
			EditorHandlerActivity::class.java.getDeclaredField("pluginTabIndices").apply {
				isAccessible = true
			}
		val tabIndexToPluginIdField =
			EditorHandlerActivity::class.java.getDeclaredField("tabIndexToPluginId").apply {
				isAccessible = true
			}

		val pluginIndices = pluginIndicesField.get(activity) as MutableMap<String, Int>
		val tabIndexToPluginId = tabIndexToPluginIdField.get(activity) as MutableMap<Int, String>

		val pos = binding.content.tabs.tabCount
		pluginIndices[pluginId] = pos
		tabIndexToPluginId[pos] = pluginId

		val dummyView = View(activity)
		binding.content.editorContainer.addView(dummyView)

		val tab =
			binding.content.tabs
				.newTab()
				.apply { text = pluginId }
		binding.content.tabs.addTab(tab)
	}

	@Test
	fun `closing active tab updates current file and displayed child to newly shown tab`() {
		addFileTab(fileA)
		addFileTab(fileB)

		// Select tab 1 (fileB)
		binding.content.tabs
			.getTabAt(1)!!
			.select()
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileB)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(1)

		// Close fileB (index 1)
		activity.closeFile(1)

		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileA)
		assertThat(activity.editorViewModel.getCurrentFileIndex()).isEqualTo(0)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(0)
		assertThat(binding.content.tabs.selectedTabPosition).isEqualTo(0)
	}

	@Test
	fun `closeOthers after closing active tab keeps the shown tab`() {
		addFileTab(fileA)
		addFileTab(fileB)
		addFileTab(fileC)

		// Select tab 0 (fileA)
		binding.content.tabs
			.getTabAt(0)!!
			.select()
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileA)

		// Close fileA. TabLayout selects tab 0 which is now fileB.
		activity.closeFile(0)

		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileB)
		assertThat(activity.editorViewModel.getCurrentFileIndex()).isEqualTo(0)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(0)
		assertThat(binding.content.tabs.selectedTabPosition).isEqualTo(0)

		// Calling closeOthers should preserve the shown tab (fileB) and close fileC
		activity.closeOthers()

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(fileB)
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileB)
	}

	@Test
	fun `closing a tab to the left of the active tab keeps the active tab and updates indices`() {
		addFileTab(fileA)
		addFileTab(fileB)
		addFileTab(fileC)

		// Select tab 2 (fileC)
		binding.content.tabs
			.getTabAt(2)!!
			.select()
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileC)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(2)

		// Close fileA (index 0)
		activity.closeFile(0)

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(fileB, fileC).inOrder()
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileC)
		assertThat(activity.editorViewModel.getCurrentFileIndex()).isEqualTo(1)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(1)
		assertThat(binding.content.tabs.selectedTabPosition).isEqualTo(1)
	}

	@Test
	fun `closing the last remaining tab clears current file and hides tabs`() {
		addFileTab(fileA)
		binding.content.tabs
			.getTabAt(0)!!
			.select()
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileA)

		activity.closeFile(0)

		assertThat(activity.editorViewModel.getCurrentFile()).isNull()
		assertThat(activity.editorViewModel.getCurrentFileIndex()).isEqualTo(-1)
		assertThat(binding.content.tabs.tabCount).isEqualTo(0)
		assertThat(binding.content.tabs.visibility).isEqualTo(View.GONE)
		assertThat(binding.content.viewContainer.displayedChild).isEqualTo(1)
	}

	@Test
	fun `closing an active plugin tab selects neighbouring file tab without desync`() {
		addFileTab(fileA)
		addPluginTab("plugin.tools")

		// Select plugin tab at position 1
		binding.content.tabs
			.getTabAt(1)!!
			.select()
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(1)

		// Close current tab (the plugin tab)
		activity.closeCurrentFile()

		assertThat(binding.content.tabs.selectedTabPosition).isEqualTo(0)
		assertThat(binding.content.editorContainer.displayedChild).isEqualTo(0)
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(fileA)
		assertThat(activity.editorViewModel.getCurrentFileIndex()).isEqualTo(0)
	}

	// Closing the last file starts a tab update, held here partway through the files until the other
	// Same.kt is closed too. Only then does the first file's name stop needing its folder.
	@Test
	fun `closing a file during a tab update neither breaks it nor leaves an old name`() {
		val reading = CountDownLatch(1)
		val release = CountDownLatch(1)
		val main = Thread.currentThread()
		val held = AtomicBoolean()
		val first =
			object : File("/tmp/test/one/Same.kt") {
				override fun getName(): String {
					if (Thread.currentThread() != main && held.compareAndSet(false, true)) {
						reading.countDown()
						release.await(10, TimeUnit.SECONDS)
					}
					return super.getName()
				}
			}
		addFileTab(first)
		addFileTab(fileA)
		addFileTab(File("/tmp/test/two/Same.kt"))
		addFileTab(fileC)

		activity.closeFile(3)
		assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue()
		activity.closeFile(2)
		waitForUpdates(stillRunning = 1)
		release.countDown()
		waitForUpdates(stillRunning = 0)

		assertThat(activity.updates.isActive).isTrue()
		assertThat(
			binding.content.tabs
				.getTabAt(0)!!
				.text
				.toString(),
		).isEqualTo("Same.kt")
	}

	@Test
	fun `a tab update that finishes after every tab is gone does nothing`() {
		addFileTab(fileA)
		addFileTab(fileB)

		activity.closeFile(1)
		// What closing the project does: no tab update follows it.
		activity.editorViewModel.removeAllFiles()
		binding.content.tabs.removeAllTabs()
		waitForUpdates(stillRunning = 0)

		assertThat(activity.updates.isActive).isTrue()
	}

	private fun waitForUpdates(stillRunning: Int) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (activity.updates.children.count() > stillRunning) {
			check(System.nanoTime() < deadline) { "Timed out waiting for the tab updates" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}
}
