package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import android.system.ErrnoException
import android.system.OsConstants
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.text.Content
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.EditorProviderImpl
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.di.APPLICATION_SCOPE
import org.appdevforall.codeonthego.editor.floating.EditorPanelDockableContent
import org.appdevforall.codeonthego.editor.floating.IdeFloatingTabController
import org.appdevforall.codeonthego.editor.utils.ContentReadWrite
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.ImageUtils
import org.appdevforall.codeonthego.utils.flashError
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.GlobalContext.startKoin
import org.koin.core.context.GlobalContext.stopKoin
import org.koin.core.qualifier.named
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
	private val appScope = CoroutineScope(SupervisorJob())
	private val binds =
		module {
			single<RecentProjectRepository> { mockk(relaxed = true) }
			single<CoroutineScope>(named(APPLICATION_SCOPE)) { appScope }
		}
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
	}

	@After
	fun tearDown() {
		appScope.cancel()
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
		mockkStatic(ContentReadWrite::class)
		try {
			with(ContentReadWrite) {
				every { any<Content>().writeTo(files[1], any()) } throws RuntimeException("not written", IOException("write failed", full))
			}

			assertThat(saveAll().isFailure).isTrue()
		} finally {
			unmockkStatic(ContentReadWrite::class)
		}

		assertThat(files.map { it.readText() }).containsExactly("edited", "text", "text").inOrder()
		assertThat(List(3) { activity.getEditorAtIndex(it)!!.isModified }).containsExactly(false, true, true).inOrder()
		assertThat(activity.areFilesSaving()).isFalse()
	}

	@Test
	fun `saving all files stops when a folder cannot be made on full storage`() {
		val onFullDisk =
			object : File(tempFolder.newFile("a.txt").path) {
				override fun getUsableSpace() = 0L
			}
		openEdited(onFullDisk)
		val next = openEdited("b.txt")
		mockkStatic(ContentReadWrite::class)
		try {
			with(ContentReadWrite) {
				every { any<Content>().writeTo(onFullDisk, any()) } throws IOException("The parent directory could not be created")
			}

			assertThat(saveAll().isFailure).isTrue()
		} finally {
			unmockkStatic(ContentReadWrite::class)
		}

		assertThat(next.readText()).isEqualTo("text")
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
	fun `the sync banner does not sync when a file cannot be saved`() {
		openEdited("a.txt").turnIntoFolder()

		activity.saveAllThenSync()
		waitUntil("the message is shown") { errors.isNotEmpty() }

		assertThat(errors).containsExactly(activity.getString(R.string.save_failed))
		assertThat(activity.editorViewModel.isSyncNeeded).isTrue()
	}

	@Test
	fun `a Gradle file saved next to a file that fails still asks for a sync`() {
		openEdited("a.txt").turnIntoFolder()
		openEdited("build.gradle")

		assertThat(saveAll().isFailure).isTrue()

		assertThat(activity.editorViewModel.isSyncNeeded).isTrue()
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
		val editor = activity.getEditorAtIndex(index)!!.editor!!
		editor.setText("edited")
		editor.markModified()
		return file
	}

	/** Makes the next write to this path fail. */
	private fun File.turnIntoFolder() {
		check(delete() && mkdir())
	}

	private fun saveAll(): Result<Any> {
		val save = activity.lifecycleScope.async { runCatching { activity.saveAllResult() } }
		waitUntil("the save ends") { save.isCompleted }
		return runBlocking { save.await() }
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
	}
}
