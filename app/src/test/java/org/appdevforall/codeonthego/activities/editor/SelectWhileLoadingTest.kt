package org.appdevforall.codeonthego.activities.editor

import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** ADFA-7758: the debugger opens the stopped line in a tab that was restored a moment ago. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SelectWhileLoadingTest.TestApp::class)
class SelectWhileLoadingTest {
	open class TestApp : BaseApplication()

	/** Can't be read before [mayRead] is open. */
	private class SlowFile(
		path: String,
	) : File(path) {
		val mayRead = CountDownLatch(1)

		override fun getPath(): String {
			if (Thread.currentThread().name.startsWith("CodeEditorView")) mayRead.await(10, TimeUnit.SECONDS)
			return super.getPath()
		}
	}

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var activity: EditorHandlerActivity
	private val binds = module { single<RecentProjectRepository> { mockk(relaxed = true) } }
	private var startedKoin = false
	private var imageChecks = 0

	@Before
	fun setUp() {
		startedKoin = GlobalContext.getOrNull() == null
		if (startedKoin) startKoin { modules(binds) } else GlobalContext.get().loadModules(listOf(binds), allowOverride = true)
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		val binding = mockk<ActivityEditorBinding>(relaxed = true)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(binding, ContentEditorBinding.inflate(activity.layoutInflater))
		activity._binding = binding
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, mockk(relaxed = true))

		// Robolectric's BitmapFactory decodes any file, so every file would open as an image.
		mockkStatic(ImageUtils::class)
		every { ImageUtils.isImage(any<File>()) } answers {
			imageChecks++
			false
		}
	}

	@After
	fun tearDown() {
		unmockkStatic(ImageUtils::class)
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
		if (startedKoin) stopKoin()
	}

	@Test
	fun `a line that is opened while the tab loads wins over the tab's saved line`() {
		val file = SlowFile(tempFolder.newFile("Main.txt").apply { writeText("line\n".repeat(300)) }.absolutePath)
		activity.openFileAndGetIndex(file, lineOf(9))
		val view = activity.content.editorContainer.getChildAt(0) as CodeEditorView
		try {
			activity.openFileAndSelect(file, lineOf(249))
			waitUntil { imageChecks == 1 }
			repeat(20) {
				idle()
				Thread.sleep(10)
			}

			file.mayRead.countDown()
			waitUntil { view.editor!!.text.lineCount > 300 }
			idle()

			assertThat(view.editor!!.cursor.leftLine).isEqualTo(249)
		} finally {
			file.mayRead.countDown()
			view.close()
		}
	}

	private fun lineOf(line: Int) = Range.pointRange(Position(line, 0))

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!condition()) {
			check(System.nanoTime() < deadline) { "Timed out" }
			idle()
			Thread.sleep(10)
		}
	}
}
