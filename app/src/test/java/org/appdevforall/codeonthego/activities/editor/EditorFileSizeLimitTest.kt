package org.appdevforall.codeonthego.activities.editor

import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.EditorProviderImpl
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.editor.floating.IdeFloatingTabController
import org.appdevforall.codeonthego.editor.ui.IDEEditor
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.eventbus.events.filetree.FileClickEvent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.handlers.FileTreeActionHandler
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.models.OpenedFile
import org.appdevforall.codeonthego.models.OpenedFilesCache
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.ui.ContentTranslatingDrawerLayout
import org.appdevforall.codeonthego.ui.MAX_EDITOR_FILE_BYTES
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
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** ADFA-7479: a file over the size limit must not be loaded, however the editor gets to it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorFileSizeLimitTest.TestApp::class)
class EditorFileSizeLimitTest {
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
		binding = mockk(relaxed = true)
		setBindingView("content", ContentEditorBinding.inflate(activity.layoutInflater))
		setBindingView("editorDrawerLayout", mockk<ContentTranslatingDrawerLayout>(relaxed = true))
		activity._binding = binding
		binding.content.tabs.addOnTabSelectedListener(activity)
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))

		// Robolectric's BitmapFactory decodes any file, so every file would open as an image.
		mockkStatic(ImageUtils::class)
		every { ImageUtils.isImage(any<File>()) } returns false
		mockkStatic(FLASHBAR_UTILS)
		every { activity.flashError(captureNullable(errors)) } returns Unit
	}

	@After
	fun tearDown() {
		DockingManager.windows.value.forEach { DockingManager.remove(it.id) }
		unmockkStatic(FLASHBAR_UTILS)
		unmockkStatic(ImageUtils::class)
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
		if (startedKoin) stopKoin()
	}

	@Test
	fun `an open file that outgrew the limit is closed, not reloaded`() {
		val small = tempFolder.newFile("small.txt")
		val big = tempFolder.newFile("big.txt")
		addFileTab(small)
		val bigView = addFileTab(big)
		recordTimestamps(small, big)
		changeOnDisk(big, MAX_EDITOR_FILE_BYTES + 1)

		checkForExternalChanges()

		assertNotReloaded(bigView)
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(small)
		assertThat(errors).hasSize(1)
		assertThat(errors.single()).contains("big.txt")
		assertThat(big.length()).isEqualTo(MAX_EDITOR_FILE_BYTES + 1)
	}

	@Test
	fun `a forced reload also closes a file that outgrew the limit`() {
		val big = tempFolder.newFile("big.txt")
		val view = addFileTab(big)
		setSize(big, MAX_EDITOR_FILE_BYTES + 1)

		checkForExternalChanges(force = true)

		assertNotReloaded(view)
		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
		assertThat(errors).hasSize(1)
	}

	@Test
	fun `files closed together share one message`() {
		val files = listOf("one.txt", "two.txt").map(tempFolder::newFile)
		files.forEach { addFileTab(it) }
		files.forEach { setSize(it, MAX_EDITOR_FILE_BYTES + 1) }

		checkForExternalChanges(force = true)

		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
		assertThat(errors).hasSize(1)
		assertThat(errors.single()).contains("one.txt, two.txt")
	}

	@Test
	fun `unsaved changes survive when the file on disk outgrew the limit`() {
		val big = tempFolder.newFile("big.txt")
		val view = addFileTab(big, modified = true)
		recordTimestamps(big)
		changeOnDisk(big, MAX_EDITOR_FILE_BYTES + 1)

		checkForExternalChanges()
		assertThat(errors.single()).contains("Kept big.txt open")
		checkForExternalChanges(force = true)

		assertNotReloaded(view)
		verify(exactly = 0) { view.markAsSaved() }
		verify(exactly = 0) { view.close() }
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(big)
	}

	@Test
	fun `closing a tab from the unsaved changes dialog survives a reload that closes another`() {
		val big = tempFolder.newFile("big.txt")
		val edited = tempFolder.newFile("edited.txt")
		val other = tempFolder.newFile("other.txt")
		var modified = true
		addFileTab(big)
		val editedView = addFileTab(edited)
		every { editedView.isModified } answers { modified }
		every { editedView.markAsSaved() } answers { modified = false }
		addFileTab(other)
		activity.setTheme(R.style.Theme_AndroidIDE)

		activity.closeFile(1) {}
		val dialog = ShadowDialog.getLatestDialog() as AlertDialog
		setSize(big, MAX_EDITOR_FILE_BYTES + 1)
		checkForExternalChanges(force = true)
		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(other)
	}

	@Test
	fun `save all skips no file when a reload closes a tab during it`() {
		val big = tempFolder.newFile("big.txt")
		val edited = tempFolder.newFile("edited.txt")
		val bigView = addFileTab(big)
		val editedView = addFileTab(edited, modified = true)
		coEvery { bigView.save() } coAnswers {
			withContext(Dispatchers.Main) { activity.closeFile(0) {} }
			false
		}
		coEvery { editedView.save() } returns true

		waitForCoroutinesOf { activity.lifecycleScope.launch { activity.saveAllResult(null) } }

		coVerify(exactly = 1) { editedView.save() }
	}

	@Test
	fun `save all writes the right file when a tab closes just after the lookup`() {
		val big = tempFolder.newFile("big.txt")
		// Posts the close from inside the lookup, so it runs before any later main-thread step.
		var armed = false
		val edited =
			object : File(tempFolder.newFile("edited.txt").path) {
				override fun equals(other: Any?): Boolean {
					if (armed) {
						armed = false
						Handler(Looper.getMainLooper()).post { activity.closeFile(0) {} }
					}
					return super.equals(other)
				}

				override fun hashCode() = super.hashCode()
			}
		val bigView = addFileTab(big)
		val editedView = addFileTab(edited, modified = true)
		coEvery { bigView.save() } answers {
			armed = true
			false
		}
		coEvery { editedView.save() } returns true

		waitForCoroutinesOf { activity.lifecycleScope.launch { activity.saveAllResult(null) } }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(edited)
		coVerify(exactly = 1) { editedView.save() }
	}

	@Test
	fun `a plugin saves the current file even when a tab before it closes`() {
		val bigView = addFileTab(tempFolder.newFile("big.txt"))
		val edited = tempFolder.newFile("edited.txt")
		val editedView = addFileTab(edited, modified = true)
		val otherView = addFileTab(tempFolder.newFile("other.txt"), modified = true)
		listOf(bigView, editedView, otherView).forEach { coEvery { it.save() } returns true }
		activity.editorViewModel.setCurrentFile(1, edited)
		val provider = EditorProviderImpl(activity)

		try {
			waitForCoroutinesOf {
				assertThat(provider.saveCurrentFile()).isTrue()
				activity.closeFile(0) {}
			}
		} finally {
			provider.dispose()
		}

		coVerify(exactly = 1) { editedView.save() }
		coVerify(exactly = 0) { otherView.save() }
	}

	@Test
	fun `a plugin saves the current file after a rename`() =
		checkPluginSaveAcrossRename { rename, save ->
			rename()
			save()
		}

	@Test
	fun `a plugin saves the current file when a rename runs before its save starts`() =
		checkPluginSaveAcrossRename { rename, save ->
			// Off the main thread, so the save only starts once the main thread is free.
			Thread { save() }.apply { start() }.join()
			rename()
		}

	private fun checkPluginSaveAcrossRename(act: (rename: () -> Unit, save: () -> Unit) -> Unit) {
		var edited = tempFolder.newFile("edited.txt")
		val oldName = edited
		val newName = tempFolder.newFile("renamed.txt")
		val editedView = addFileTab(edited, modified = true)
		every { editedView.file } answers { edited }
		every { editedView.updateFile(any()) } answers { edited = firstArg() }
		coEvery { editedView.save() } returns true
		activity.editorViewModel.setCurrentFile(0, oldName)
		val provider = EditorProviderImpl(activity)
		var accepted = false

		try {
			waitForCoroutinesOf {
				act({ activity.onFileRenamed(FileRenameEvent(oldName, newName)) }, { accepted = provider.saveCurrentFile() })
			}
		} finally {
			provider.dispose()
		}

		assertThat(accepted).isTrue()
		coVerify(exactly = 1) { editedView.save() }
	}

	@Test
	fun `a plugin saves the current file when a tab before it closes behind a plugin tab`() {
		addFileTab(tempFolder.newFile("big.txt"))
		val edited = tempFolder.newFile("edited.txt")
		val editedView = addFileTab(edited, modified = true)
		val otherView = addFileTab(tempFolder.newFile("other.txt"), modified = true)
		listOf(editedView, otherView).forEach { coEvery { it.save() } returns true }
		activity.editorViewModel.setCurrentFile(1, edited)
		selectNewPluginTab()
		val provider = EditorProviderImpl(activity)

		try {
			waitForCoroutinesOf {
				activity.closeFile(0) {}
				assertThat(provider.saveCurrentFile()).isTrue()
			}
		} finally {
			provider.dispose()
		}

		coVerify(exactly = 1) { editedView.save() }
		coVerify(exactly = 0) { otherView.save() }
	}

	@Test
	fun `a plugin's failed save does not crash the app`() {
		val edited = tempFolder.newFile("edited.txt")
		val view = addFileTab(edited, modified = true)
		coEvery { view.save() } throws IOException("disk full")
		activity.editorViewModel.setCurrentFile(0, edited)
		val provider = EditorProviderImpl(activity)
		val uncaught = mutableListOf<Throwable>()
		val mainHandler = Thread.currentThread().uncaughtExceptionHandler
		Thread.currentThread().setUncaughtExceptionHandler { _, e -> uncaught += e }

		try {
			waitForCoroutinesOf { assertThat(provider.saveCurrentFile()).isTrue() }
		} finally {
			Thread.currentThread().uncaughtExceptionHandler = mainHandler
			provider.dispose()
		}

		coVerify(exactly = 1) { view.save() }
		assertThat(uncaught).isEmpty()
		assertThat(activity.areFilesSaving()).isFalse()
	}

	@Test
	fun `a save counts as running as soon as it has its editor`() {
		val file = tempFolder.newFile("edited.txt")
		val view = addFileTab(file, modified = true)
		coEvery { view.save() } returns true
		var savingAfterLookup: Boolean? = null
		every { view.isModified } answers {
			// First read in the main-thread step that finds the editor. The posted check runs right after it.
			if (savingAfterLookup == null) {
				Handler(Looper.getMainLooper()).postAtFrontOfQueue {
					savingAfterLookup = savingAfterLookup ?: activity.areFilesSaving()
				}
			}
			true
		}

		waitForCoroutinesOf { activity.lifecycleScope.launch { activity.saveFileResult(file) } }

		// Otherwise a recreate right then releases the editor, and the save writes nothing.
		assertThat(savingAfterLookup).isTrue()
		assertThat(activity.areFilesSaving()).isFalse()
		coVerify(exactly = 1) { view.save() }
	}

	@Test
	fun `save all skips no file when one is renamed during it`() {
		val first = tempFolder.newFile("first.txt")
		var edited = tempFolder.newFile("edited.txt")
		val oldName = edited
		val newName = tempFolder.newFile("renamed.txt")
		val firstView = addFileTab(first)
		val editedView = addFileTab(edited, modified = true)
		every { editedView.file } answers { edited }
		every { editedView.updateFile(any()) } answers { edited = firstArg() }
		coEvery { firstView.save() } coAnswers {
			withContext(Dispatchers.Main) { activity.onFileRenamed(FileRenameEvent(oldName, newName)) }
			false
		}
		coEvery { editedView.save() } returns true

		waitForCoroutinesOf { activity.lifecycleScope.launch { activity.saveAllResult(null) } }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(first, newName)
		coVerify(exactly = 1) { editedView.save() }
	}

	@Test
	fun `a tab edited again during its save keeps its unsaved mark`() {
		val file = tempFolder.newFile("edited.txt")
		val view = addFileTab(file, modified = true)
		coEvery { view.save() } returns true
		val tab = binding.content.tabs.getTabAt(0)!!
		tab.text = "*edited.txt"

		waitForCoroutinesOf { activity.lifecycleScope.launch { activity.saveAllResult(null) } }

		assertThat(tab.text.toString()).isEqualTo("*edited.txt")
	}

	@Test
	fun `a file exactly at the limit still reloads`() {
		val file = tempFolder.newFile("limit.txt")
		val view = addFileTab(file)
		recordTimestamps(file)
		changeOnDisk(file, MAX_EDITOR_FILE_BYTES)

		checkForExternalChanges()

		val editor = view.editor!!
		verify(exactly = 1) { editor.setText(match<CharSequence> { it.length.toLong() == MAX_EDITOR_FILE_BYTES }) }
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
		assertThat(errors).isEmpty()
	}

	@Test
	fun `a changed archive keeps its tab and its listing`() {
		val archive = tempFolder.newFile("app.APK")
		val view = addFileTab(archive)
		recordTimestamps(archive)
		changeOnDisk(archive, MAX_EDITOR_FILE_BYTES + 1)

		checkForExternalChanges()

		assertNotReloaded(view)
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(archive)
		assertThat(errors).isEmpty()
	}

	@Test
	fun `opening a file over the limit is refused with a message`() {
		val big = tempFolder.newFile("big.txt")
		setSize(big, MAX_EDITOR_FILE_BYTES + 1)

		assertThat(activity.openFileAndGetIndex(big, null)).isEqualTo(-1)

		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
		assertThat(errors.single()).contains("big.txt")
	}

	@Test
	fun `the file tree refuses a file over the limit but selects one that is already open`() {
		val open = tempFolder.newFile("open.txt")
		addFileTab(open, modified = true)
		addFileTab(tempFolder.newFile("other.txt"))
		val closed = tempFolder.newFile("closed.txt")
		listOf(open, closed).forEach { setSize(it, MAX_EDITOR_FILE_BYTES + 1) }
		binding.content.tabs
			.getTabAt(1)!!
			.select()

		tapInFileTree(closed)
		assertThat(errors.single()).contains("closed.txt")

		tapInFileTree(open)
		assertThat(errors).hasSize(1)
		assertThat(activity.editorViewModel.getCurrentFile()).isEqualTo(open)
	}

	@Test
	fun `restoring tabs skips files over the limit and names them once`() {
		val small = tempFolder.newFile("small.txt")
		// Already open, so the restore selects its tab instead of building a real editor view.
		addFileTab(small)
		val big = tempFolder.newFile("big.txt")
		setSize(big, MAX_EDITOR_FILE_BYTES + 1)
		val cache =
			OpenedFilesCache(
				projectPath = ProjectManagerImpl.getInstance().projectDirPath,
				selectedFile = big.absolutePath,
				allFiles = listOf(small, big).map { OpenedFile(it.absolutePath, Range(Range.NONE)) },
			)

		val restore =
			EditorHandlerActivity::class.java
				.getDeclaredMethod("onReadOpenedFilesCache", OpenedFilesCache::class.java)
				.apply { isAccessible = true }
		waitForCoroutinesOf { restore.invoke(activity, cache) }

		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(small)
		assertThat(errors).hasSize(1)
		assertThat(errors.single()).contains("big.txt")
	}

	@Test
	fun `a file that outgrew the limit stays docked, as the floating window would read it again`() {
		ShadowSettings.setCanDrawOverlays(true)
		val big = tempFolder.newFile("big.txt")
		val view = addFileTab(big, modified = true)
		setSize(big, MAX_EDITOR_FILE_BYTES + 1)

		waitForCoroutinesOf { IdeFloatingTabController(activity).undock(0) }

		coVerify(exactly = 0) { view.save() }
		assertThat(DockingManager.windows.value).isEmpty()
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(big)
		assertThat(errors.single()).contains("big.txt")
	}

	@Test
	fun `unsaved text over the limit is saved but stays docked`() {
		ShadowSettings.setCanDrawOverlays(true)
		val file = tempFolder.newFile("grown.txt")
		var modified = true
		val view = addFileTab(file)
		every { view.isModified } answers { modified }
		coEvery { view.save() } answers {
			setSize(file, MAX_EDITOR_FILE_BYTES + 1)
			modified = false
			true
		}
		activity.editorViewModel.areFilesModified = true

		waitForCoroutinesOf { IdeFloatingTabController(activity).undock(0) }

		coVerify(exactly = 1) { view.save() }
		assertThat(DockingManager.windows.value).isEmpty()
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
		assertThat(activity.editorViewModel.areFilesModified).isFalse()
		assertThat(errors.single()).contains("grown.txt")
	}

	@Test
	fun `text typed while undock saves is saved too, before the tab closes`() {
		ShadowSettings.setCanDrawOverlays(true)
		val file = tempFolder.newFile("notes.txt")
		var unsavedEdits = 2
		val view = addFileTab(file)
		every { view.isModified } answers { unsavedEdits > 0 }
		coEvery { view.save() } answers {
			unsavedEdits--
			true
		}

		waitForCoroutinesOf { IdeFloatingTabController(activity).undock(0) }

		assertThat(unsavedEdits).isEqualTo(0)
		assertThat(DockingManager.windows.value).hasSize(1)
		assertThat(activity.editorViewModel.getOpenedFiles()).isEmpty()
	}

	@Test
	fun `undock gives up when every save is followed by another edit`() {
		ShadowSettings.setCanDrawOverlays(true)
		val file = tempFolder.newFile("reformatted.txt")
		var saves = 0
		val view = addFileTab(file, modified = true)
		coEvery { view.save() } answers {
			// Ends the loop if nothing limits it, so that a failure is not a hang.
			if (++saves == 50) throw RuntimeException("Saved without limit")
			true
		}

		waitForCoroutinesOf { IdeFloatingTabController(activity).undock(0) }

		assertThat(saves).isEqualTo(3)
		assertThat(DockingManager.windows.value).isEmpty()
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
	}

	@Test
	fun `a tab stays docked when writing its deleted file back fails`() {
		ShadowSettings.setCanDrawOverlays(true)
		val file = tempFolder.newFile("deleted.txt")
		val view = addFileTab(file)
		coEvery { view.save() } throws RuntimeException("disk full")
		check(file.delete())

		waitForCoroutinesOf { IdeFloatingTabController(activity).undock(0) }

		assertThat(DockingManager.windows.value).isEmpty()
		assertThat(activity.editorViewModel.getOpenedFiles()).containsExactly(file)
	}

	@Test
	fun `an edit made between the write and the end of a save is still unsaved`() {
		val file = tempFolder.newFile("notes.txt").apply { writeText("old") }
		activity.setTheme(R.style.Theme_AndroidIDE)
		val view = CodeEditorView(activity, file, Range.NONE) {}
		val scope = CoroutineScope(SupervisorJob())
		try {
			val editor = view.editor!!
			waitUntil { editor.text.toString() == "old" && editor.isEditable && !view.isModified }
			editor.setText("edited")
			waitUntil { editor.hasMeasuredLines() }
			editor.markModified()

			// The write is done, but the main thread has not run since: a plugin's edit goes first.
			val save = scope.async(Dispatchers.Main.immediate) { view.save() }
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
			while (file.readText() != "edited") check(System.nanoTime() < deadline) { "Timed out" }
			assertThat(editor.isEditable).isFalse()
			editor.text.insert(0, 0, "more ")
			waitUntil { save.isCompleted }

			assertThat(runBlocking { save.await() }).isTrue()
			assertThat(view.isModified).isTrue()
			assertThat(file.readText()).isEqualTo("edited")
		} finally {
			scope.cancel()
			view.close()
		}
	}

	@Test
	fun `text typed as soon as a save allows typing again is still unsaved`() {
		val file = tempFolder.newFile("notes.txt").apply { writeText("old") }
		activity.setTheme(R.style.Theme_AndroidIDE)
		val view = CodeEditorView(activity, file, Range.NONE) {}
		val scope = CoroutineScope(SupervisorJob())
		try {
			val editor = view.editor!!
			waitUntil { editor.text.toString() == "old" && editor.isEditable && !view.isModified }
			editor.setText("edited")
			waitUntil { editor.hasMeasuredLines() }
			editor.markModified()

			// save() resumes here, off the main thread, right after it allows typing again.
			var typed = false
			val typesOnResume =
				object : CoroutineDispatcher() {
					override fun dispatch(
						context: CoroutineContext,
						block: Runnable,
					) {
						if (!typed && editor.isEditable && file.readText() == "edited") {
							typed = true
							editor.text.insert(0, 0, "more ")
						}
						Dispatchers.IO.dispatch(context, block)
					}
				}
			val save = scope.async(typesOnResume) { view.save() }
			waitUntil { save.isCompleted }

			assertThat(runBlocking { save.await() }).isTrue()
			assertThat(typed).isTrue()
			assertThat(view.isModified).isTrue()
			assertThat(file.readText()).isEqualTo("edited")
		} finally {
			scope.cancel()
			view.close()
		}
	}

	/** The editor measures new text on another thread, and an insert before that ends throws. */
	private fun IDEEditor.hasMeasuredLines() = layout.layoutWidth != Int.MAX_VALUE / 10

	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private fun setBindingView(
		name: String,
		value: Any,
	) = ActivityEditorBinding::class.java
		.getDeclaredField(name)
		.apply { isAccessible = true }
		.set(binding, value)

	private fun addFileTab(
		file: File,
		modified: Boolean = false,
	): CodeEditorView {
		val ideEditor = mockk<IDEEditor>(relaxed = true)
		val view = mockk<CodeEditorView>(relaxed = true)
		every { view.parent } returns null
		every { view.file } returns file
		every { view.editor } returns ideEditor
		every { view.isModified } returns modified

		activity.editorViewModel.addFile(file)
		binding.content.editorContainer.addView(view)
		binding.content.tabs.addTab(
			binding.content.tabs
				.newTab()
				.apply { text = file.name },
		)
		return view
	}

	/** Adds a plugin tab after the file tabs and selects it, as opening one does. */
	private fun selectNewPluginTab() {
		val tabs = binding.content.tabs
		val position = tabs.tabCount
		activityField<MutableMap<String, Int>>("pluginTabIndices")["plugin"] = position
		activityField<MutableMap<Int, String>>("tabIndexToPluginId")[position] = "plugin"
		val tab = tabs.newTab()
		tabs.addTab(tab)
		tabs.selectTab(tab)
	}

	@Suppress("UNCHECKED_CAST")
	private fun <T> activityField(name: String): T =
		EditorHandlerActivity::class.java
			.getDeclaredField(name)
			.apply { isAccessible = true }
			.get(activity) as T

	private fun assertNotReloaded(view: CodeEditorView) {
		val editor = view.editor!!
		verify(exactly = 0) { editor.setText(any<CharSequence>()) }
	}

	private fun tapInFileTree(file: File) {
		val event = FileClickEvent(file).apply { put(Context::class.java, activity) }
		waitForCoroutinesOf { FileTreeActionHandler().onFileClicked(event) }
	}

	/** What onPause does: remembers the time each open file last changed. */
	@Suppress("UNCHECKED_CAST")
	private fun recordTimestamps(vararg files: File) {
		val timestamps =
			EditorHandlerActivity::class.java
				.getDeclaredField("fileTimestamps")
				.apply { isAccessible = true }
				.get(activity) as MutableMap<String, Long>
		files.forEach { timestamps[it.absolutePath] = it.lastModified() }
	}

	private fun changeOnDisk(
		file: File,
		size: Long,
	) {
		val before = file.lastModified()
		setSize(file, size)
		check(file.setLastModified(before + TimeUnit.MINUTES.toMillis(1)))
	}

	/** Sparse, so it takes almost no time or disk space. */
	private fun setSize(
		file: File,
		size: Long,
	) = RandomAccessFile(file, "rw").use { it.setLength(size) }

	private fun checkForExternalChanges(force: Boolean = false) = waitForCoroutinesOf { activity.checkForExternalFileChanges(force) }

	/** Waits only for what [action] starts: the activity's scope also runs collectors that never end. */
	private fun waitForCoroutinesOf(action: () -> Unit) {
		val job = activity.lifecycleScope.coroutineContext.job
		val alreadyRunning = job.children.toSet()
		action()
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
		while (job.children.any { it !in alreadyRunning }) {
			check(System.nanoTime() < deadline) { "Timed out waiting for the activity's coroutines" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private companion object {
		const val FLASHBAR_UTILS = "org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt"
	}
}
