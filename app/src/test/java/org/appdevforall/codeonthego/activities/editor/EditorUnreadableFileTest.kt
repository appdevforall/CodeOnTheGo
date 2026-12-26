package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.models.OpenedFile
import org.appdevforall.codeonthego.models.OpenedFilesCache
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.ImageUtils
import org.junit.After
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
import java.io.File
import java.util.concurrent.TimeUnit

/** ADFA-7836: a folder, or any file that cannot be read, must not crash the editor. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorUnreadableFileTest.TestApp::class)
class EditorUnreadableFileTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var binding: ActivityEditorBinding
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

		// Robolectric's BitmapFactory decodes any file, so every file would open as an image.
		mockkStatic(ImageUtils::class)
		every { ImageUtils.isImage(any<File>()) } returns false
	}

	@After
	fun tearDown() {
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
		val file = tempFolder.newFile("notes.txt")
		// Already open, so the restore selects its tab instead of building a real editor view.
		addFileTab(file)
		val folder = tempFolder.newFolder("assets")
		val cache =
			OpenedFilesCache(
				projectPath = ProjectManagerImpl.getInstance().projectDirPath,
				selectedFile = folder.absolutePath,
				allFiles = listOf(folder, file).map { OpenedFile(it.absolutePath, Range(Range.NONE)) },
			)

		restoreTabs(cache)

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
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

	private fun assertShowsReadFailure(file: File) {
		val existedBefore = file.exists()
		val view = CodeEditorView(activity, file, Range(Range.NONE)) {}
		try {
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

	private fun addFileTab(file: File) {
		val view = mockk<CodeEditorView>(relaxed = true)
		every { view.parent } returns null
		every { view.file } returns file
		every { view.isModified } returns false
		activity.editorViewModel.addFile(file)
		binding.content.editorContainer.addView(view)
		binding.content.tabs.addTab(binding.content.tabs.newTab())
	}

	/** Waits only for what the restore starts: the activity's scope also runs collectors that never end. */
	private fun restoreTabs(cache: OpenedFilesCache) {
		val job = activity.lifecycleScope.coroutineContext.job
		val alreadyRunning = job.children.toSet()
		EditorHandlerActivity::class.java
			.getDeclaredMethod("onReadOpenedFilesCache", OpenedFilesCache::class.java)
			.apply { isAccessible = true }
			.invoke(activity, cache)
		waitUntil("the tabs are restored") { job.children.none { it !in alreadyRunning } }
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
}
