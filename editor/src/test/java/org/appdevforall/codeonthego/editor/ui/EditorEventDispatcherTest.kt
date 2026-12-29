package org.appdevforall.codeonthego.editor.ui

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSelectedEvent
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList

/** Dispatchers.IO has 64 threads for the whole app, so an editor must not hold one while it waits. */
@RunWith(RobolectricTestRunner::class)
class EditorEventDispatcherTest {
	private val scope = CoroutineScope(Dispatchers.Default)
	private val listener = Listener()

	class Listener {
		val received = CopyOnWriteArrayList<Path>()

		@Subscribe
		fun onSelected(event: DocumentSelectedEvent) {
			received.add(event.selectedFile)
		}
	}

	@After
	fun tearDown() {
		scope.cancel()
		EventBus.getDefault().unregister(listener)
	}

	@Test
	fun `closed editors leave the IO threads free`() =
		runBlocking<Unit> {
			// Never more than 10 open at once.
			repeat(10) { round ->
				val dispatchers = List(10) { startDispatcher() }
				assertIoRuns("after ${round * 10} closed editors")
				dispatchers.forEach { it.destroy() }
			}

			assertIoRuns("after 100 closed editors")
		}

	@Test
	fun `open editors leave the IO threads free`() =
		runBlocking<Unit> {
			repeat(100) { startDispatcher() }

			assertIoRuns("with 100 open editors")
		}

	@Test
	fun `events arrive in the order they were sent`() =
		runBlocking<Unit> {
			EventBus.getDefault().register(listener)
			val paths = List(200) { Paths.get("/file$it") }
			val dispatcher = EditorEventDispatcher(openEditor())
			paths.forEach { dispatcher.dispatch(DocumentSelectedEvent(it)) }

			waitForEvents(paths.size)

			assertThat(listener.received).containsExactlyElementsIn(paths).inOrder()
		}

	@Test
	fun `an event sent after the editor closed is dropped`() =
		runBlocking<Unit> {
			EventBus.getDefault().register(listener)
			val dispatcher = EditorEventDispatcher(openEditor())
			dispatcher.dispatch(DocumentSelectedEvent(Paths.get("/before")))
			waitForEvents(1)

			dispatcher.destroy()
			dispatcher.dispatch(DocumentSelectedEvent(Paths.get("/after")))
			delay(200)

			assertThat(listener.received).containsExactlyElementsIn(listOf(Paths.get("/before")))
		}

	@Test
	fun `a failed event does not stop the events after it`() =
		runBlocking<Unit> {
			EventBus.getDefault().register(listener)
			val broken = mockk<IDEEditor> { every { isReleased } throws IllegalStateException("broken editor") }
			EditorEventDispatcher(broken).dispatch(DocumentSelectedEvent(Paths.get("/broken")))
			EditorEventDispatcher(openEditor()).dispatch(DocumentSelectedEvent(Paths.get("/next")))

			waitForEvents(1)

			assertThat(listener.received).containsExactly(Paths.get("/next"))
		}

	private fun startDispatcher() = EditorEventDispatcher()

	private fun openEditor() = mockk<IDEEditor> { every { isReleased } returns false }

	/** Several rounds, so that the dispatchers started just before get to where they wait. */
	private suspend fun assertIoRuns(moment: String) {
		repeat(5) {
			// Not withContext: it cannot be cancelled while it waits for a thread, so a failure would hang.
			val ran = CompletableDeferred<Boolean>()
			scope.launch(Dispatchers.IO) { ran.complete(true) }
			assertWithMessage("work on Dispatchers.IO ran $moment").that(withTimeoutOrNull(5_000) { ran.await() }).isTrue()
			delay(10)
		}
	}

	private suspend fun waitForEvents(count: Int) {
		withTimeoutOrNull(5_000) { while (listener.received.size < count) delay(5) }
	}
}
