package org.appdevforall.codeonthego.editor.ui

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.managers.PreferenceManager
import org.appdevforall.codeonthego.projects.FileManager
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** ADFA-7479: replacing the whole text must not copy it twice to announce the change. */
@RunWith(RobolectricTestRunner::class)
class ReplacedTextChangeEventTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val file = File("/tmp/ReplacedTextChangeEventTest.txt")
	private val events = LinkedBlockingQueue<DocumentChangeEvent>()

	@Before
	fun setUp() {
		val app = mockk<BaseApplication>(relaxed = true) { every { prefManager } returns PreferenceManager(context) }
		mockkObject(BaseApplication.Companion)
		every { BaseApplication.baseInstance } returns app
		EventBus.getDefault().register(this)
	}

	@After
	fun tearDown() {
		EventBus.getDefault().unregister(this)
		unmockkObject(BaseApplication.Companion)
	}

	@Subscribe
	fun onChange(event: DocumentChangeEvent) {
		events += event
	}

	@Test
	fun `a replaced text is announced with one shared copy`() {
		val editor = editorWithFile()

		editor.setText("line one\nline two")

		val event = nextEvent()
		assertThat(event.changeType).isEqualTo(ChangeType.NEW_TEXT)
		assertThat(event.changedText).isEqualTo("line one\nline two")
		assertThat(event.changedText).isSameInstanceAs(documentContent())
	}

	@Test
	fun `an insert still announces only the inserted text`() {
		val editor = editorWithFile()
		editor.setText("ac")
		nextEvent()
		awaitLineWidths(editor)

		editor.text.insert(0, 1, "b")

		val event = nextEvent()
		assertThat(event.changeType).isEqualTo(ChangeType.INSERT)
		assertThat(event.changedText).isEqualTo("b")
		assertThat(documentContent()).isEqualTo("abc")
	}

	private fun editorWithFile() =
		IDEEditor(Robolectric.buildActivity(Activity::class.java).setup().get()).apply {
			file = this@ReplacedTextChangeEventTest.file
		}

	/** The editor measures new text on another thread, and an insert before that ends throws. */
	private fun awaitLineWidths(editor: IDEEditor) {
		val notMeasured = Int.MAX_VALUE / 10
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (editor.layout.layoutWidth == notMeasured) {
			check(System.nanoTime() < deadline) { "The line widths were not measured" }
			Thread.sleep(10)
		}
	}

	/** The event's full text: FileManager moves it here, off the event. */
	private fun documentContent() = FileManager.getActiveDocument(file.toPath())!!.content

	private fun nextEvent(): DocumentChangeEvent {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (System.nanoTime() < deadline) {
			ShadowLooper.idleMainLooper()
			events.poll(10, TimeUnit.MILLISECONDS)?.let { return it }
		}
		error("No DocumentChangeEvent was posted")
	}
}
