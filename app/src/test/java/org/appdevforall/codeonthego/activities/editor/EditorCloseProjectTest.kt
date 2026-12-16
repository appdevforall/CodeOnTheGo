package org.appdevforall.codeonthego.activities.editor

import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.di.APPLICATION_SCOPE
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.viewmodel.RecentProjectsViewModel
import org.junit.After
import org.junit.Before
import org.junit.Test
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
import java.io.File
import java.util.concurrent.TimeUnit

/** ADFA-2383: closing a project with nothing unsaved must not write its files. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorCloseProjectTest.TestApp::class)
class EditorCloseProjectTest {
	open class TestApp : BaseApplication()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var binding: ActivityEditorBinding
	private val recentProjects =
		mockk<RecentProjectsViewModel>(relaxed = true) {
			every { getCloseable<AutoCloseable>(any()) } returns null
		}

	private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private val binds = module { single<CoroutineScope>(named(APPLICATION_SCOPE)) { appScope } }
	private var startedKoin = false

	@Before
	fun setUp() {
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		ViewModelProvider(activity, viewModelFactory { initializer { recentProjects } })[RecentProjectsViewModel::class.java]
		binding = mockk(relaxed = true)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(binding, ContentEditorBinding.inflate(activity.layoutInflater))
		activity._binding = binding
	}

	@After
	fun tearDown() {
		appScope.cancel()
		if (startedKoin) stopKoin()
	}

	@Test
	fun `closing with nothing unsaved writes no file and leaves the Modified date alone`() {
		val editor = openFile(modified = false)

		closeDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		coVerify(exactly = 0) { editor.save() }
		verify(exactly = 0) { recentProjects.updateProjectModifiedDate(any()) }
		assertThat(activity.isFinishing).isTrue()
	}

	@Test
	fun `closing after a file was saved updates the Modified date without writing again`() {
		val editor = openFile(modified = false)
		activity.editorViewModel.hasSavedFiles = true

		closeDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		coVerify(exactly = 0) { editor.save() }
		verify(exactly = 1) { recentProjects.updateProjectModifiedDate(any()) }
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

		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!saved) {
			check(System.nanoTime() < deadline) { "The edited file was never saved" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private fun openFile(modified: Boolean) = openFile { modified }

	private fun openFile(isModified: () -> Boolean): CodeEditorView {
		val file = File("/tmp/test/A.kt")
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
}
