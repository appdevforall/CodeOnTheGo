package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import androidx.lifecycle.lifecycleScope
import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.mockk.mockk
import kotlinx.coroutines.job
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.ui.ContentTranslatingDrawerLayout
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

/** ADFA-7940: loading a file's text again removes its breakpoints, so only a changed file may do it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorReloadOnResumeTest.TestApp::class)
class EditorReloadOnResumeTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private lateinit var binding: ActivityEditorBinding
	private val views = mutableListOf<CodeEditorView>()
	private val binds = module { single<RecentProjectRepository> { mockk(relaxed = true) } }
	private var startedKoin = false

	@Before
	fun setUp() {
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		binding = mockk(relaxed = true)
		setBindingView("content", ContentEditorBinding.inflate(activity.layoutInflater))
		setBindingView("editorDrawerLayout", mockk<ContentTranslatingDrawerLayout>(relaxed = true))
		activity._binding = binding
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))
	}

	@After
	fun tearDown() {
		views.forEach { it.close() }
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
		if (startedKoin) stopKoin()
	}

	@Test
	fun `a file opened while the editor was in the background is not loaded again`() {
		recordTimestamp(tempFolder.newFile("Other.java"))
		val loads = countLoads(open(tempFolder.newFile("Main.java").apply { writeText("old") }))

		checkForExternalChanges()

		assertThat(loads()).isEqualTo(0)
	}

	@Test
	fun `a file that changed while its tab was closed is not loaded again after it opens`() {
		val file = tempFolder.newFile("Main.java").apply { writeText("old") }
		recordTimestamp(file)
		changeOnDisk(file, "new")
		val loads = countLoads(open(file))

		checkForExternalChanges()

		assertThat(loads()).isEqualTo(0)
	}

	@Test
	fun `a file that changed on disk after it was opened is loaded again`() {
		val file = tempFolder.newFile("Main.java").apply { writeText("old") }
		val view = open(file)
		changeOnDisk(file, "new")

		checkForExternalChanges()

		assertThat(view.editor!!.text.toString()).isEqualTo("new")
	}

	@Test
	fun `a file replaced by an older copy is loaded again`() {
		val file = tempFolder.newFile("Main.java").apply { writeText("new") }
		val view = open(file)
		changeOnDisk(file, "restored", minutes = -1)

		checkForExternalChanges()

		assertThat(view.editor!!.text.toString()).isEqualTo("restored")
	}

	/** Opens [file] the way a stop at a breakpoint does, and waits until its text is there. */
	private fun open(file: File): CodeEditorView {
		assertThat(activity.openFileAndGetIndex(file, null)).isEqualTo(0)
		// Not getEditorForFile: the view has no file until its text is there.
		val view = binding.content.editorContainer.getChildAt(0) as CodeEditorView
		views += view
		val editor = view.editor!!
		waitUntil { editor.text.toString() == file.readText() && editor.isEditable && !view.isModified }
		return view
	}

	private fun countLoads(view: CodeEditorView): () -> Int {
		var loads = 0
		view.editor!!.subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
			if (event.action == ContentChangeEvent.ACTION_SET_NEW_TEXT) loads++
		}
		return { loads }
	}

	/** What onPause does for a file that is open then. */
	@Suppress("UNCHECKED_CAST")
	private fun recordTimestamp(file: File) {
		val timestamps =
			EditorHandlerActivity::class.java
				.getDeclaredField("fileTimestamps")
				.apply { isAccessible = true }
				.get(activity) as MutableMap<String, Long>
		timestamps[file.absolutePath] = file.lastModified()
	}

	private fun changeOnDisk(
		file: File,
		text: String,
		minutes: Long = 1,
	) {
		val before = file.lastModified()
		file.writeText(text)
		check(file.setLastModified(before + TimeUnit.MINUTES.toMillis(minutes)))
	}

	private fun setBindingView(
		name: String,
		value: Any,
	) = ActivityEditorBinding::class.java
		.getDeclaredField(name)
		.apply { isAccessible = true }
		.set(binding, value)

	/** Waits only for what the check starts: the activity's scope also runs collectors that never end. */
	private fun checkForExternalChanges() {
		val job = activity.lifecycleScope.coroutineContext.job
		val alreadyRunning = job.children.toSet()
		activity.checkForExternalFileChanges()
		waitUntil { job.children.all { it in alreadyRunning } }
	}

	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}
}
