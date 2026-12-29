package org.appdevforall.codeonthego.editor.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSelectedEvent
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Closing a tab sends the close event and releases the editor at once (ADFA-7904). */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class EditorCloseEventTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val received = CopyOnWriteArrayList<String>()
	private val selectedReached = CountDownLatch(1)
	private val selectedMayFinish = CountDownLatch(1)

	@Subscribe
	fun onOpen(event: DocumentOpenEvent) {
		received += "open ${event.openedFile}"
	}

	@Subscribe
	fun onClose(event: DocumentCloseEvent) {
		received += "close ${event.closedFile}"
	}

	@Subscribe
	fun onSelected(event: DocumentSelectedEvent) {
		selectedReached.countDown()
		selectedMayFinish.await(5, TimeUnit.SECONDS)
	}

	@Before
	fun setUp() = EventBus.getDefault().register(this)

	@After
	fun tearDown() = EventBus.getDefault().unregister(this)

	@Test
	fun `every closed file is reported`() {
		val files = List(40) { "/closed$it.txt" }

		files.forEach { open(it).close() }

		waitForLastEvent()
		assertThat(received.filter { it.startsWith("close") }).containsExactlyElementsIn(files.map { "close $it" }).inOrder()
	}

	@Test
	fun `a file reopened while its close waits is reported closed first`() {
		val file = "/reopened.txt"
		val first = open(file)
		waitForEvent("open $file")
		// Holds up the close, which is behind this event.
		first.onEditorSelected()
		assertThat(selectedReached.await(5, TimeUnit.SECONDS)).isTrue()

		first.close()
		val second = open(file)
		// Time for the open to overtake the close, if it can.
		Thread.sleep(300)
		selectedMayFinish.countDown()

		waitForEvent("close $file")
		waitForEvents("open $file", count = 2)
		assertThat(received).containsExactly("open $file", "close $file", "open $file").inOrder()
		second.release()
	}

	@Test
	fun `an editor released without a close reports no close`() {
		open("/recreated.txt").release()

		waitForLastEvent()
		assertThat(received).doesNotContain("close /recreated.txt")
	}

	private fun open(path: String) = IDEEditor(context).apply { file = File(path) }

	private fun IDEEditor.close() {
		notifyClose()
		release()
	}

	/** Events arrive in order, so everything sent before this one has been handled. */
	private fun waitForLastEvent() {
		val last = open("/last.txt")
		waitForEvent("open /last.txt")
		last.release()
	}

	private fun waitForEvent(event: String) = waitForEvents(event, count = 1)

	private fun waitForEvents(
		event: String,
		count: Int,
	) {
		val deadline = System.nanoTime() + 5_000_000_000
		while (received.count { it == event } < count && System.nanoTime() < deadline) Thread.sleep(1)
	}
}
