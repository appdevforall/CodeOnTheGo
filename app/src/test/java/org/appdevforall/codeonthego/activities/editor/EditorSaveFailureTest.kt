package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import android.system.ErrnoException
import android.system.OsConstants
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.text.Content
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.file.SaveFileAction
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.EditorProviderImpl
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.editor.floating.EditorPanelDockableContent
import org.appdevforall.codeonthego.editor.floating.IdeFloatingTabController
import org.appdevforall.codeonthego.editor.ui.IDEEditor
import org.appdevforall.codeonthego.editor.utils.ContentReadWrite
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.quickbuild.GenerateSourcesDeferral
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.ImageUtils
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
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
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** ADFA-7011: a file that cannot be saved must not crash the app, nor leave other files unsaved. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorSaveFailureTest.TestApp::class)
class EditorSaveFailureTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private val errors = mutableListOf<String?>()

	/** What the editor asked for after a save, in order: a sync, a resource build. */
	private val followUps = mutableListOf<String>()
	private val syncObserver = Observer<Boolean> { if (it) followUps += "sync" }
	private val binds = module { single<RecentProjectRepository> { mockk(relaxed = true) } }
	private var startedKoin = false

	@Before
	fun setUp() {
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))
		val binding = mockk<ActivityEditorBinding>(relaxed = true)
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
		mockkObject(GenerateSourcesDeferral.Companion)
		every { GenerateSourcesDeferral.notifyResourceSaved() } answers { followUps += "resources" }
		activity.editorViewModel._isSyncNeeded.observeForever(syncObserver)
	}

	@After
	fun tearDown() {
		while (activity.editorViewModel.getOpenedFileCount() > 0) {
			activity.getEditorAtIndex(0)?.markAsSaved()
			activity.closeFile(0) {}
		}
		DockingManager.windows.value.forEach { DockingManager.remove(it.id) }
		activity.editorViewModel._isSyncNeeded.removeObserver(syncObserver)
		unmockkObject(GenerateSourcesDeferral.Companion)
		unmockkStatic(ContentReadWrite::class)
		unmockkStatic(FLASHBAR_UTILS)
		unmockkStatic(ImageUtils::class)
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
		if (startedKoin) stopKoin()
	}

	@Test
	fun `saving all files tries every file and then fails`() {
		openEdited("a.txt").turnIntoFolder()
		val writable = openEdited("b.txt")
		openEdited("c.txt").turnIntoFolder()
		val last = openEdited("d.txt")

		val failure = saveAll().exceptionOrNull()

		assertThat(failure).isInstanceOf(IOException::class.java)
		assertThat(failure).hasMessageThat().contains("a.txt")
		assertThat(listOf(writable, last).map { it.readText() }).containsExactly("edited", "edited")
		assertThat(List(4) { activity.getEditorAtIndex(it)!!.isModified }).containsExactly(true, false, true, false).inOrder()
		assertThat(activity.areFilesSaving()).isFalse()
	}

	@Test
	fun `saving all files stops at the first failure when the storage is full`() {
		val files = listOf("a.txt", "b.txt", "c.txt").map(::openEdited)
		val full = ErrnoException("write", OsConstants.ENOSPC)
		failWrites(files[1], RuntimeException("not written", IOException("write failed", full)))

		assertThat(saveAll().isFailure).isTrue()

		assertThat(files.map { it.readText() }).containsExactly("edited", "text", "text").inOrder()
		assertThat(List(3) { activity.getEditorAtIndex(it)!!.isModified }).containsExactly(false, true, true).inOrder()
		assertThat(activity.areFilesSaving()).isFalse()
	}

	@Test
	fun `a full disk stops only the save of its own files`() {
		val folder = tempFolder.newFolder("card")
		val onFullDisk = openEdited(OnSmallDisk(File(folder, "a.txt"), free = 0))
		val nextToIt = openEdited(OnSmallDisk(File(tempFolder.root, "b.txt"), free = 0))
		val elsewhere = openEdited("c.txt")
		check(folder.deleteRecursively())
		failWrites(onFullDisk, IOException("The parent directory could not be created"))

		assertThat(saveAll().isFailure).isTrue()

		assertThat(listOf(nextToIt, elsewhere).map { it.readText() }).containsExactly("text", "edited").inOrder()
	}

	@Test
	fun `a file that cannot be written on a disk without space for apps does not stop the others`() {
		val readOnly = openEdited(OnSmallDisk(File(tempFolder.root, "a.txt"), free = 0))
		val nextToIt = openEdited(OnSmallDisk(File(tempFolder.root, "b.txt"), free = 0))
		failWrites(readOnly, IOException("Read-only file system"))

		assertThat(saveAll().isFailure).isTrue()

		assertThat(nextToIt.readText()).isEqualTo("edited")
	}

	@Test
	fun `a save fails when its tab is discarded before the write fails`() {
		val file = openEdited("a.txt")
		val view = activity.getEditorAtIndex(0)!!
		failWrites(file, IOException("I/O error"), before = view::markAsSaved)

		assertThat(saveAll().isFailure).isTrue()
	}

	@Test
	fun `a save fails when the lost file of a tab without edits cannot be written again`() {
		val file = openEdited("a.txt")
		activity.getEditorAtIndex(0)!!.markAsSaved()
		check(file.delete())
		failWrites(file, IOException("Read-only file system"))

		assertThat(saveAll().isFailure).isTrue()
	}

	@Test
	fun `a tab without edits whose folder is gone does not fail the save of the others`() {
		val folder = tempFolder.newFolder("src")
		openEdited(File(folder, "a.txt"))
		activity.getEditorAtIndex(0)!!.markAsSaved()
		check(folder.deleteRecursively() && folder.createNewFile())
		val edited = openEdited("b.txt")

		assertThat(saveAll().isSuccess).isTrue()

		assertThat(edited.readText()).isEqualTo("edited")
	}

	@Test
	fun `a failed save asks for the sync of a Gradle file that it wrote, but starts no build`() {
		openEdited("a.txt").turnIntoFolder()
		openEdited("build.gradle")
		openEdited("AndroidManifest.xml")

		assertThat(saveAll().isFailure).isTrue()

		assertThat(followUps).containsExactly("sync")
	}

	@Test
	fun `a failed save of a file that Gradle reads does not lose the sync of the others`() {
		// A later save of this file alone would ask for nothing.
		openEdited("libs.versions.toml").turnIntoFolder()
		openEdited("build.gradle")

		assertThat(saveAll().isFailure).isTrue()

		assertThat(followUps).containsExactly("sync")
	}

	@Test
	fun `a full disk that cut off a Gradle script brings no sync until its next save`() {
		// Gradle takes an empty settings.gradle without an error, and the project loses its modules.
		openEdited("build.gradle")
		failWrites(openEdited("settings.gradle"), DISK_FULL)

		assertThat(saveAll().isFailure).isTrue()
		assertThat(followUps).isEmpty()

		unmockkStatic(ContentReadWrite::class)
		assertThat(saveAll().isSuccess).isTrue()
	}

	@Test
	fun `the Save button asks for the sync before the resource build takes the Gradle slot`() {
		openEdited("AndroidManifest.xml")
		openEdited("build.gradle")
		every { activity.flashSuccess(any<Int>()) } returns Unit

		tapSave()

		assertThat(followUps).containsExactly("sync", "resources").inOrder()
	}

	@Test
	fun `the Save button starts the resource build for what a failed save wrote`() {
		openEdited("a.txt").turnIntoFolder()
		openEdited("AndroidManifest.xml")

		tapSave()

		assertThat(followUps).containsExactly("resources")
	}

	@Test
	fun `the Save button starts no build on a full disk`() {
		openEdited("AndroidManifest.xml")
		failWrites(openEdited("a.txt"), DISK_FULL)

		tapSave()

		assertThat(followUps).isEmpty()
	}

	@Test
	fun `undocking a file that cannot be saved keeps its tab and its edits`() {
		ShadowSettings.setCanDrawOverlays(true)
		openEdited("a.txt").turnIntoFolder()

		IdeFloatingTabController(activity).undock(0)
		waitUntil("the message is shown") { ShadowToast.shownToastCount() > 0 }

		assertThat(ShadowToast.getTextOfLatestToast()).isEqualTo(activity.getString(R.string.msg_undock_save_failed, "a.txt"))
		assertThat(editorText(0)).isEqualTo("edited")
		assertThat(activity.getEditorAtIndex(0)!!.isModified).isTrue()
		assertThat(DockingManager.windows.value).isEmpty()
	}

	@Test
	fun `closing a floating window whose file cannot be saved names the file`() {
		val panel =
			mockk<EditorPanelDockableContent>(relaxed = true) {
				every { id } returns "a.txt"
				every { title } returns "a.txt"
				every { isModified } returns true
				coEvery { save() } throws IOException("read-only")
			}
		IdeFloatingTabController(activity).start()
		shadowOf(Looper.getMainLooper()).idle()
		DockingManager.undock(panel, WindowBounds(0, 0, 100, 100))

		DockingManager.close("a.txt")
		waitUntil("the message is shown") { ShadowToast.shownToastCount() > 0 }

		assertThat(ShadowToast.getTextOfLatestToast()).contains("a.txt")
		verify { panel.release() }
	}

	@Test
	fun `the Save button of a floating window says that its file cannot be saved`() {
		val file = tempFolder.newFile("a.txt").apply { writeText("text") }
		val panel = EditorPanelDockableContent(file) {}
		val view = panel.onCreateView(activity, mockk(relaxed = true)) as CodeEditorView
		try {
			waitUntil("the text is shown") { view.editor!!.text.toString() == "text" && view.file == file }
			view.editor!!.setText("edited")
			view.markModified()
			file.turnIntoFolder()

			val confirm = activity.lifecycleScope.async { runCatching { panel.actions.first { it.id == "ide.floating.save" }.onInvoke() } }
			waitUntil("the save ends") { confirm.isCompleted }

			assertThat(runBlocking { confirm.await() }.getOrNull()).isFalse()
			assertThat(ShadowToast.getTextOfLatestToast()).contains("a.txt")
			assertThat(panel.isModified).isTrue()
		} finally {
			panel.release()
		}
	}

	@Test
	fun `a plugin saving a file that cannot be saved shows a message`() {
		openEdited("a.txt").turnIntoFolder()
		val provider = EditorProviderImpl(activity)
		try {
			provider.saveCurrentFile()
			waitUntil("the message is shown") { errors.isNotEmpty() }
		} finally {
			provider.dispose()
		}

		assertThat(errors).containsExactly(activity.getString(R.string.save_failed))
		assertThat(editorText(0)).isEqualTo("edited")
	}

	/** Opens a new file in the last tab, waits for its text and edits it. */
	private fun openEdited(name: String) = openEdited(File(tempFolder.root, name))

	private fun openEdited(file: File): File {
		file.writeText("text")
		val index = activity.openFileAndGetIndex(file, null)
		waitUntil("${file.name} loads") { editorText(index) == "text" && activity.getEditorAtIndex(index)?.file == file }
		activity.getEditorAtIndex(index)!!.editor!!.edit("edited")
		return file
	}

	private fun IDEEditor.edit(text: String) {
		setText(text)
		markModified()
	}

	/** Makes each write to [file] fail with [error], after [before]. */
	private fun failWrites(
		file: File,
		error: Exception,
		before: () -> Unit = {},
	) {
		mockkStatic(ContentReadWrite::class)
		with(ContentReadWrite) {
			every { any<Content>().writeTo(file, any()) } answers {
				before()
				throw error
			}
		}
	}

	/** A file on a disk of its own size, with [free] bytes left. */
	private class OnSmallDisk(
		file: File,
		private val free: Long,
	) : File(file.path) {
		override fun getParentFile() = super.getParentFile()?.let { OnSmallDisk(it, free) }

		override fun getTotalSpace() = 1L

		override fun getUsableSpace() = free
	}

	/** Makes the next write to this path fail. */
	private fun File.turnIntoFolder() {
		check(delete() && mkdir())
	}

	private fun saveAll() = finish { activity.saveAllResult() }

	private fun tapSave() {
		val action = SaveFileAction(activity, 0)
		val data = ActionData.create(activity)
		action.postExec(data, finish { action.execAction(data) }.getOrThrow())
	}

	private fun <T> finish(save: suspend () -> T): Result<T> {
		val result = activity.lifecycleScope.async { runCatching { save() } }
		waitUntil("the save ends") { result.isCompleted }
		return runBlocking { result.await() }
	}

	private fun editorText(index: Int) =
		activity
			.getEditorAtIndex(index)
			?.editor
			?.text
			?.toString()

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
		const val FLASHBAR_UTILS = "org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt"
		val DISK_FULL =
			RuntimeException("not written", IOException("write failed", ErrnoException("write", OsConstants.ENOSPC)))
	}
}
