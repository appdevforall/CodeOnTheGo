package org.appdevforall.codeonthego.activities.editor

import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.utils.ImageUtils
import org.appdevforall.codeonthego.utils.IntentUtils
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = EditorOpenImageTest.TestApp::class)
class EditorOpenImageTest {
	open class TestApp : BaseApplication()

	private val image = File("/tmp/test/app/src/main/res/drawable/logo.png")
	private val pluginManager = mockk<PluginManager>()
	private lateinit var activity: EditorHandlerActivity

	@Before
	fun setUp() {
		Dispatchers.setMain(UnconfinedTestDispatcher())
		mockkStatic(ImageUtils::class, IntentUtils::class)
		mockkObject(IDEApplication.Companion)
		every { ImageUtils.isImage(image) } returns true
		every { IntentUtils.openImage(any(), any()) } just Runs
		every { IDEApplication.getPluginManager() } returns pluginManager
		activity = Robolectric.buildActivity(EditorHandlerActivity::class.java).get()
	}

	@After
	fun tearDown() {
		unmockkAll()
		Dispatchers.resetMain()
	}

	@Test
	fun givenAPluginThatShowsImages_whenOpeningAnImage_thenThePluginShowsItInsteadOfAnotherApp() {
		every { pluginManager.delegateFileOpen(image) } returns true

		val editor = runBlocking { activity.openFile(image, null) }

		assertThat(editor).isNull()
		verify(exactly = 1) { pluginManager.delegateFileOpen(image) }
		verify(exactly = 0) { IntentUtils.openImage(any(), any()) }
	}

	@Test
	fun givenNoPluginShowsImages_whenOpeningAnImage_thenAnotherAppShowsIt() {
		every { pluginManager.delegateFileOpen(image) } returns false

		val editor = runBlocking { activity.openFile(image, null) }

		assertThat(editor).isNull()
		verify(exactly = 1) { IntentUtils.openImage(activity, image) }
	}
}
