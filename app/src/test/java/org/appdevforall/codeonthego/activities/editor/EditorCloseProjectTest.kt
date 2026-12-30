package org.appdevforall.codeonthego.activities.editor

import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.di.APPLICATION_SCOPE
import org.appdevforall.codeonthego.editor.floating.EditorPanelDockableContent
import org.appdevforall.codeonthego.editor.floating.IdeFloatingTabController
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.repositories.RecentProjectRepositoryImpl
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.canonicalProjectLocation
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSettings
import java.io.File
import java.util.concurrent.TimeUnit

/** ADFA-2383: closing a project with nothing unsaved must not write its files. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorCloseProjectTest.TestApp::class)
class EditorCloseProjectTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var binding: ActivityEditorBinding
	private lateinit var room: RecentProjectRoomDatabase
	private val previousProjectPath = ProjectManagerImpl.getInstance().projectDirPath

	private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private val binds =
		module {
			single<CoroutineScope>(named(APPLICATION_SCOPE)) { appScope }
			single<RecentProjectRepository> { RecentProjectRepositoryImpl(room.recentProjectDao()) }
		}
	private var startedKoin = false

	@Before
	fun setUp() {
		// The first use of this scope posts a job to the main thread. When a save uses it first, on a
		// background thread, the test can end before the job runs. The job is then lost, and the next
		// test waits for it.
		ProcessLifecycleOwner.get().lifecycleScope
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		ProjectManagerImpl.getInstance().projectPath = tempFolder.root.path
		room = Room.inMemoryDatabaseBuilder(activity, RecentProjectRoomDatabase::class.java).build()
		runBlocking {
			room.recentProjectDao().insert(
				RecentProject(name = "App", createdAt = "1", location = projectLocation(), lastModified = NOT_MODIFIED),
			)
		}
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))
		binding = mockk(relaxed = true)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(binding, ContentEditorBinding.inflate(activity.layoutInflater))
		activity._binding = binding
	}

	@After
	fun tearDown() {
		// A Recents write still running when the database closes never ends, and the next test waits for it.
		try {
			waitUntil("the Recents writes finish") { isIdle(ProcessLifecycleOwner.get().lifecycleScope) }
		} finally {
			appScope.cancel()
			DockingManager.windows.value.forEach { DockingManager.remove(it.id) }
			Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
			ProjectManagerImpl.getInstance().projectPath = previousProjectPath
			room.close()
			if (startedKoin) stopKoin()
		}
	}

	@Test
	fun `closing with nothing unsaved writes no file and leaves the Modified date alone`() {
		val editor = openFile(modified = false)

		closeDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		waitUntil("the project closes") { activity.isFinishing && isIdle(appScope) && isIdle(ProcessLifecycleOwner.get().lifecycleScope) }

		coVerify(exactly = 0) { editor.save() }
		assertThat(modifiedDate()).isEqualTo(NOT_MODIFIED)
	}

	@Test
	fun `saving a file in a tab updates the Modified date`() {
		val file = tempFolder.newFile("notes.txt")
		activity.openFileAndGetIndex(file, null)

		saveEdit(activity.getEditorAtIndex(0)!!)

		waitUntil("the Modified date changes") { modifiedDate() != NOT_MODIFIED }
	}

	@Test
	fun `saving a file in a floating window updates the Modified date`() {
		ShadowSettings.setCanDrawOverlays(true)
		openFile(modified = false)
		IdeFloatingTabController(activity).undock(0)
		waitUntil("the file is undocked") { DockingManager.windows.value.isNotEmpty() }
		val window =
			DockingManager.windows.value
				.single()
				.content as EditorPanelDockableContent

		saveEdit(window.onCreateView(activity, mockk(relaxed = true)) as CodeEditorView)

		waitUntil("the Modified date changes") { modifiedDate() != NOT_MODIFIED }
	}

	@Test
	fun `a file edited while the dialog is open is saved`() {
		var modified = false
		var saved = false
		val editor = openFile { modified }
		coEvery { editor.save() } answers {
			saved = true
			modified = false
			true
		}
		val dialog = closeDialog()
		modified = true

		dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

		waitUntil("the edited file is saved") { saved }
	}

	private fun saveEdit(view: CodeEditorView) {
		val editor = view.editor!!
		// The view sets the file once it has loaded; an edit made before that is overwritten.
		waitUntil("the file loads") { editor.file != null }
		editor.setText("edited")
		editor.markModified()

		val save = appScope.async { view.save() }
		waitUntil("the file is saved") { save.isCompleted }

		assertThat(editor.file!!.readText()).isEqualTo("edited")
	}

	private fun projectLocation() = tempFolder.root.canonicalProjectLocation()

	private fun modifiedDate() = runBlocking { room.recentProjectDao().getProjectByLocation(projectLocation())!!.lastModified }

	private fun isIdle(scope: CoroutineScope) =
		scope.coroutineContext.job.children
			.none()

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

	private fun openFile(modified: Boolean) = openFile { modified }

	private fun openFile(isModified: () -> Boolean): CodeEditorView {
		val file = tempFolder.newFile("A.txt")
		val editor = mockk<CodeEditorView>(relaxed = true)
		every { editor.parent } returns null
		every { editor.file } returns file
		every { editor.isModified } answers { isModified() }
		activity.editorViewModel.addFile(file)
		binding.content.editorContainer.addView(editor)
		binding.content.tabs.addTab(binding.content.tabs.newTab())
		return editor
	}

	private fun closeDialog(): AlertDialog {
		activity.doConfirmProjectClose()
		return ShadowDialog.getLatestDialog() as AlertDialog
	}

	private companion object {
		const val NOT_MODIFIED = "1"
	}
}
