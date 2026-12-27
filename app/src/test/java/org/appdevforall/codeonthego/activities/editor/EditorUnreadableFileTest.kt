package org.appdevforall.codeonthego.activities.editor

import android.content.DialogInterface
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.MoreExecutors
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.EditorProviderImpl
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.editor.floating.IdeFloatingTabController
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.models.OpenedFile
import org.appdevforall.codeonthego.models.OpenedFilesCache
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.plugins.extensions.FileTabMenuItem
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.ActionMenuUtils
import org.appdevforall.codeonthego.utils.ImageUtils
import org.appdevforall.codeonthego.utils.flashError
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.GlobalContext.startKoin
import org.koin.core.context.GlobalContext.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** ADFA-7836: a folder, or any file that cannot be read, must not crash the editor. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorUnreadableFileTest.TestApp::class)
class EditorUnreadableFileTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var binding: ActivityEditorBinding
	private val errors = mutableListOf<String?>()
	private val binds = module { single<RecentProjectRepository> { mockk(relaxed = true) } }
	private var startedKoin = false

	@Before
	fun setUp() {
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))
		binding = mockk(relaxed = true)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(binding, ContentEditorBinding.inflate(activity.layoutInflater))
		activity._binding = binding
		binding.content.tabs.addOnTabSelectedListener(activity)

		// Robolectric's BitmapFactory decodes any file, so every file would open as an image.
		mockkStatic(ImageUtils::class)
		every { ImageUtils.isImage(any<File>()) } returns false
		mockkStatic(FLASHBAR_UTILS)
		every { activity.flashError(captureNullable(errors)) } returns Unit
	}

	@After
	fun tearDown() {
		while (activity.editorViewModel.getOpenedFileCount() > 0) {
			activity.getEditorAtIndex(0)?.markAsSaved()
			activity.closeFile(0) {}
		}
		DockingManager.windows.value.forEach { DockingManager.remove(it.id) }
		unmockkStatic(FLASHBAR_UTILS)
		unmockkStatic(ImageUtils::class)
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
		if (startedKoin) stopKoin()
	}

	@Test
	fun `a folder is not opened`() {
		val folder = tempFolder.newFolder("assets")

		assertThat(activity.openFileAndGetIndex(folder, null)).isEqualTo(-1)

		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
		assertThat(binding.content.tabs.tabCount).isEqualTo(0)
	}

	@Test
	fun `restoring tabs skips a file that became a folder and keeps the others`() {
		val file = tempFolder.newFile("notes.txt").apply { writeText("text") }
		val folder = tempFolder.newFolder("assets")
		val cache =
			OpenedFilesCache(
				projectPath = ProjectManagerImpl.getInstance().projectDirPath,
				selectedFile = folder.absolutePath,
				allFiles = listOf(folder, file).map { OpenedFile(it.absolutePath, Range(Range.NONE)) },
			)

		restoreTabs(cache)

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
		waitUntil("the other file loads") { editorText(0) == "text" }
		assertThat(errors).isEmpty()
	}

	@Test
	fun `restoring tabs reports a selected file that cannot be read only once`() {
		val unreadable = tempFolder.newFile("denied.txt").apply { setReadable(false) }
		assumeFalse("root can read any file", unreadable.canRead())
		val others = List(3) { tempFolder.newFile("$it.txt") }
		val cache =
			OpenedFilesCache(
				projectPath = ProjectManagerImpl.getInstance().projectDirPath,
				selectedFile = unreadable.absolutePath,
				allFiles = (listOf(unreadable) + others).map { OpenedFile(it.absolutePath, Range(Range.NONE)) },
			)

		restoreTabs(cache)
		// The read ends on its own, maybe after the restore. Its tab closes as its message is shown.
		waitUntil("the unreadable tab closes") { activity.editorViewModel.getOpenedFiles() == others }

		assertThat(errors.single()).contains("denied.txt")
	}

	@Test
	fun `restoring tabs selects the tab that was selected`() {
		val files = List(3) { tempFolder.newFile("$it.txt") }
		val cache =
			OpenedFilesCache(
				projectPath = ProjectManagerImpl.getInstance().projectDirPath,
				selectedFile = files[1].absolutePath,
				allFiles = files.map { OpenedFile(it.absolutePath, Range(Range.NONE)) },
			)

		restoreTabs(cache)

		assertThat(binding.content.tabs.selectedTabPosition).isEqualTo(1)
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(files[1])
	}

	@Test
	fun `a plugin saves the current file while another tab closes`() {
		openLoaded("a.txt")
		val current = openLoaded("b.txt")
		val other = openLoaded("c.txt")
		edit(1)
		edit(2)
		val tabs = binding.content.tabs
		tabs.selectTab(tabs.getTabAt(1))
		val editors = binding.content.editorContainer
		val provider = EditorProviderImpl(activity)
		try {
			// As in the middle of a close: the view is gone, and the current index is not updated yet.
			val closing = editors.getChildAt(0)
			editors.removeViewAt(0)
			val plugin = thread { provider.saveCurrentFile() }
			plugin.join(500)
			editors.addView(closing, 0)
			waitUntil("the plugin gets its answer") { !plugin.isAlive }
			tabs.selectTab(tabs.getTabAt(0))

			waitUntil("the file is saved") { current.readText() == "edited" }
			assertThat(other.readText()).isEqualTo("text")
		} finally {
			provider.dispose()
		}
	}

	@Test
	fun `a plugin saves the file that was current when it asked`() {
		val files = listOf("a.txt", "b.txt").map(::openLoaded)
		edit(0)
		edit(1)
		val tabs = binding.content.tabs
		tabs.selectTab(tabs.getTabAt(1))
		val provider = EditorProviderImpl(activity)
		try {
			val plugin = thread { provider.saveCurrentFile() }
			plugin.join(500)
			// The user switches tabs before the main thread gets to the save.
			tabs.selectTab(tabs.getTabAt(0))
			assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(files[0])

			waitUntil("a file is saved") { !plugin.isAlive && files.any { it.readText() == "edited" } }
			assertThat(files.map { it.readText() }).containsExactly("text", "edited").inOrder()
		} finally {
			provider.dispose()
		}
	}

	@Test
	fun `a plugin saves the current file after it was renamed`() {
		val file = openLoaded("a.txt")
		edit(0)
		val renamed = rename(file, "b.txt")
		val provider = EditorProviderImpl(activity)
		try {
			assertThat(provider.saveCurrentFile()).isTrue()

			waitUntil("the renamed file is saved") { renamed.readText() == "edited" }
			assertThat(file.exists()).isFalse()
		} finally {
			provider.dispose()
		}
	}

	@Test
	fun `a plugin saves the current file when it is renamed before the save runs`() {
		val file = openLoaded("a.txt")
		edit(0)
		val provider = EditorProviderImpl(activity)
		try {
			assertThat(provider.saveCurrentFile()).isTrue()
			val renamed = rename(file, "b.txt")

			waitUntil("the renamed file is saved") { renamed.readText() == "edited" }
			assertThat(file.exists()).isFalse()
		} finally {
			provider.dispose()
		}
	}

	@Test
	fun `closing the other tabs keeps the current file after it was renamed`() {
		val file = openLoaded("a.txt")
		openLoaded("b.txt")
		openLoaded("c.txt")
		val tabs = binding.content.tabs
		tabs.selectTab(tabs.getTabAt(1))
		tabs.selectTab(tabs.getTabAt(0))
		val renamed = rename(file, "renamed.txt")

		activity.closeOthers()

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(renamed)
	}

	@Test
	fun `the open tabs stay saved when a file closes behind a plugin tab`() {
		openLoaded("a.txt")
		val current = openLoaded("b.txt")
		showPluginTab()

		activity.closeFile(0) {}

		assertThat(savedTabs()).contains(current.absolutePath)
	}

	@Test
	fun `an edit that a plugin was told failed does not run later`() {
		openLoaded("a.txt")
		val provider = EditorProviderImpl(activity)
		try {
			val answer = AtomicReference<Boolean>()
			// Nothing runs the main thread meanwhile, so the request times out.
			thread { answer.set(provider.insertTextAtCursor("late")) }.join()
			assertThat(answer.get()).isFalse()

			shadowOf(Looper.getMainLooper()).idle()

			assertThat(editorText(0)).isEqualTo("text")
		} finally {
			provider.dispose()
		}
	}

	@Test
	fun `a tab whose file cannot be read closes with a message and the other tabs stay saved`() {
		val file = tempFolder.newFile("notes.txt").apply { writeText("text") }
		activity.openFileAndGetIndex(file, null)
		waitUntil("the first file loads") { editorText(0) == "text" }

		assertThat(activity.openFileAndGetIndex(unreadableFile(), null)).isEqualTo(1)
		waitUntil("the message is shown") { errors.isNotEmpty() }

		assertThat(errors.single()).contains("gone.txt")
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
		assertThat(binding.content.tabs.tabCount).isEqualTo(1)
		assertThat(activity.getCurrentEditor()?.file).isEqualTo(file)
		assertThat(savedTabs()).contains(file.absolutePath)
	}

	@Test
	fun `a tab whose file is renamed before its read fails still closes`() {
		val unreadable = unreadableFile()
		val renamed = tempFolder.newFile("renamed.txt")
		activity.openFileAndGetIndex(unreadable, null)

		activity.onFileRenamed(FileRenameEvent(unreadable, renamed))
		waitUntil("the message is shown") { errors.isNotEmpty() }

		assertThat(errors.single()).contains("renamed.txt")
		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
	}

	@Test
	fun `a tab whose read fails before it is added still closes`() {
		// Reads on the calling thread, so the read ends inside the editor's constructor.
		mockkStatic(THREAD_POOL_DISPATCHER)
		every { newSingleThreadContext(any()) } answers { MoreExecutors.newDirectExecutorService().asCoroutineDispatcher() }
		try {
			activity.openFileAndGetIndex(unreadableFile(), null)
		} finally {
			unmockkStatic(THREAD_POOL_DISPATCHER)
		}
		waitUntil("the message is shown") { errors.isNotEmpty() }

		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
	}

	@Test
	fun `a tab edited before its read fails closes without asking`() {
		activity.openFileAndGetIndex(unreadableFile(), null)
		edit(0)
		waitUntil("the message is shown") { errors.isNotEmpty() }

		assertThat(ShadowDialog.getLatestDialog()).isNull()
		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
	}

	@Test
	fun `recreating the editor just after a tab opens does not crash`() {
		val crash = AtomicReference<Throwable>()
		val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
		Thread.setDefaultUncaughtExceptionHandler { _, error -> crash.set(error) }
		try {
			activity.openFileAndGetIndex(tempFolder.newFile("a.txt"), null)
			// As a recreate does: the content goes, and the scope the tab titles are worked out in stays.
			activity._binding = null
			val titles = activity.editorScope().coroutineContext.job
			waitUntil("the titles are done") { titles.children.none() }
		} finally {
			activity._binding = binding
			Thread.setDefaultUncaughtExceptionHandler(previousHandler)
		}

		assertThat(crash.get()).isNull()
	}

	@Test
	fun `an editor given a new file before its read fails drops that file`() {
		val renamed = tempFolder.newFile("renamed.txt")

		assertShowsReadFailure(File(tempFolder.root, "gone.txt")) { it.updateFile(renamed) }

		assertThat(renamed.readText()).isEmpty()
	}

	@Test
	fun `a list of opened files does not change when a tab closes`() {
		val file = openLoaded("a.txt")
		val opened = activity.editorViewModel.getOpenedFiles()

		activity.closeFile(0) {}

		assertThat(opened).containsExactly(file)
	}

	@Test
	fun `saving all files skips none when a tab closes meanwhile`() {
		openLoaded("a.txt")
		val edited = listOf(openLoaded("b.txt"), openLoaded("c.txt"))
		edit(1)
		edit(2)

		saveAllAndAfterTheFirst { activity.closeFile(0) {} }

		assertThat(edited.map { it.readText() }).containsExactly("edited", "edited")
	}

	@Test
	fun `saving all files does not write back a file deleted meanwhile`() {
		openLoaded("a.txt")
		val deleted = openLoaded("b.txt")

		saveAllAndAfterTheFirst {
			activity.closeFile(1) {}
			deleted.delete()
		}

		assertThat(deleted.exists()).isFalse()
	}

	@Test
	fun `undocking a file closes its own tab when another tab closes meanwhile`() {
		ShadowSettings.setCanDrawOverlays(true)
		openLoaded("a.txt")
		openLoaded("b.txt")
		val other = openLoaded("c.txt")
		edit(1)

		IdeFloatingTabController(activity).undock(1)
		activity.closeFile(0) {}
		waitUntil("the file is undocked") { DockingManager.windows.value.isNotEmpty() }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(other)
	}

	@Test
	fun `the undock menu item undocks its own file when another tab closes meanwhile`() {
		ShadowSettings.setCanDrawOverlays(true)
		openLoaded("a.txt")
		openLoaded("b.txt")
		val other = openLoaded("c.txt")
		val items = slot<List<FileTabMenuItem>>()
		mockkObject(ActionMenuUtils)
		try {
			every { ActionMenuUtils.showPopupWindow(any(), any(), capture(items)) } returns Unit
			activity.onTabReselected(binding.content.tabs.getTabAt(1)!!)
		} finally {
			unmockkObject(ActionMenuUtils)
		}

		activity.closeFile(0) {}
		items.captured.first().action()
		waitUntil("the file is undocked") { DockingManager.windows.value.isNotEmpty() }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(other)
	}

	@Test
	fun `undocking a file whose own tab closes meanwhile opens no window`() {
		ShadowSettings.setCanDrawOverlays(true)
		openLoaded("a.txt")
		edit(0)

		launchAndWait("the undock ends") {
			IdeFloatingTabController(activity).undock(0)
			activity.getEditorAtIndex(0)!!.markAsSaved()
			activity.closeFile(0) {}
		}

		assertThat(DockingManager.windows.value).isEmpty()
	}

	@Test
	fun `answering the dialog of a tab that is already closed still runs what waits for it`() {
		openLoaded("a.txt")
		edit(0)
		var ran = false
		activity.closeFile(0) { ran = true }
		val dialog = ShadowDialog.getLatestDialog() as AlertDialog
		activity.getEditorAtIndex(0)!!.markAsSaved()
		activity.closeFile(0) {}

		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()

		waitUntil("the waiting action runs") { ran }
	}

	@Test
	fun `closing an edited file closes its own tab when another tab closes meanwhile`() {
		openLoaded("a.txt")
		openLoaded("b.txt")
		val other = openLoaded("c.txt")
		edit(1)
		activity.closeFile(1) {}
		val dialog = ShadowDialog.getLatestDialog() as AlertDialog

		activity.closeFile(0) {}
		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
		waitUntil("the dialog closes a tab") { activity.editorViewModel.getOpenedFileCount() == 1 }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(other)
	}

	@Test
	fun `an editor whose path is a folder says so and stays read-only`() = assertShowsReadFailure(tempFolder.newFolder("assets"))

	@Test
	fun `an editor whose file is gone says so and stays read-only`() = assertShowsReadFailure(File(tempFolder.root, "gone.txt"))

	@Test
	fun `an editor with a readable file shows its text and can be edited`() {
		val file = tempFolder.newFile("notes.txt").apply { writeText("text") }
		val view = CodeEditorView(activity, file, Range(Range.NONE)) {}
		try {
			waitUntil("the text is shown") { view.editor!!.text.toString() == "text" }

			assertThat(view.editor!!.isEditable).isTrue()
			assertThat(view.file).isEqualTo(file)
		} finally {
			view.close()
		}
	}

	private fun assertShowsReadFailure(
		file: File,
		beforeTheReadEnds: (CodeEditorView) -> Unit = {},
	) {
		val existedBefore = file.exists()
		val view = CodeEditorView(activity, file, Range(Range.NONE)) {}
		try {
			beforeTheReadEnds(view)
			val message = activity.getString(R.string.msg_invalid_incoming_file)
			waitUntil("the message is shown") { view.editor!!.text.toString() == message }

			assertThat(view.editor!!.isEditable).isFalse()
			assertThat(view.isModified).isFalse()

			// Even if something marks it modified, a save must not write the message to the path.
			view.markModified()
			assertThat(view.file).isNull()
			assertThat(runBlocking { view.save() }).isFalse()
			assertThat(file.exists()).isEqualTo(existedBefore)
		} finally {
			view.close()
		}
	}

	/** Passes the check, then fails to read, like a file deleted in between. */
	private fun unreadableFile() =
		object : File(tempFolder.root, "gone.txt") {
			override fun isFile() = true
		}

	/** Opens a new file in the last tab and waits for its text. */
	private fun openLoaded(name: String): File {
		val file = tempFolder.newFile(name).apply { writeText("text") }
		val index = activity.openFileAndGetIndex(file, null)
		waitUntil("$name loads") { editorText(index) == "text" && activity.getEditorAtIndex(index)?.file == file }
		return file
	}

	/** As the file tree does. */
	private fun rename(
		file: File,
		name: String,
	): File {
		val renamed = File(file.parentFile, name)
		check(file.renameTo(renamed))
		activity.onFileRenamed(FileRenameEvent(file, renamed))
		return renamed
	}

	/** Adds a plugin's tab after the files' tabs and selects it. */
	private fun showPluginTab() {
		val content = binding.content
		val position = content.tabs.tabCount

		@Suppress("UNCHECKED_CAST")
		fun map(name: String) =
			EditorHandlerActivity::class.java
				.getDeclaredField(name)
				.apply { isAccessible = true }
				.get(activity) as MutableMap<Any, Any>
		map("tabIndexToPluginId")[position] = "some.plugin.tab"
		map("pluginTabIndices")["some.plugin.tab"] = position
		content.editorContainer.addView(View(activity))
		content.tabs.addTab(content.tabs.newTab(), true)
	}

	private fun EditorHandlerActivity.editorScope() =
		BaseEditorActivity::class.java
			.getDeclaredField("editorActivityScope")
			.apply { isAccessible = true }
			.get(this) as CoroutineScope

	private fun edit(index: Int) {
		val editor = activity.getEditorAtIndex(index)!!.editor!!
		editor.setText("edited")
		editor.markModified()
	}

	/** Saves all files, and runs [action] on the main thread once the first one is done. */
	private fun saveAllAndAfterTheFirst(action: () -> Unit) {
		val save =
			activity.lifecycleScope.async {
				activity.saveAllResult { progress, _ ->
					if (progress == 1) runBlocking(Dispatchers.Main) { action() }
				}
			}
		waitUntil("the files are saved") { save.isCompleted }
		runBlocking { save.await() }
	}

	private fun editorText(index: Int) =
		activity
			.getEditorAtIndex(index)
			?.editor
			?.text
			?.toString()

	private fun restoreTabs(cache: OpenedFilesCache) =
		launchAndWait("the tabs are restored") {
			EditorHandlerActivity::class.java
				.getDeclaredMethod("onReadOpenedFilesCache", OpenedFilesCache::class.java)
				.apply { isAccessible = true }
				.invoke(activity, cache)
		}

	/** Waits only for what [action] starts: the activity's scope also runs collectors that never end. */
	private fun launchAndWait(
		what: String,
		action: () -> Unit,
	) {
		val job = activity.lifecycleScope.coroutineContext.job
		val alreadyRunning = job.children.toSet()
		action()
		waitUntil(what) { job.children.none { it !in alreadyRunning } }
	}

	/** What onPause saves, to restore the tabs from on the next start. */
	private fun savedTabs(): String? {
		activity.saveOpenedFiles()
		return (activity.application as BaseApplication).prefManager.getString(EditorHandlerActivity.PREF_KEY_OPEN_FILES_CACHE, null)
	}

	private fun waitUntil(
		what: String,
		condition: () -> Boolean,
	) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out waiting until $what" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private companion object {
		const val THREAD_POOL_DISPATCHER = "kotlinx.coroutines.ThreadPoolDispatcherKt"
		const val FLASHBAR_UTILS = "org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt"
	}
}
