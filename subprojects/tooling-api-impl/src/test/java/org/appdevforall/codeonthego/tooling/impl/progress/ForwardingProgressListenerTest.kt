package org.appdevforall.codeonthego.tooling.impl.progress

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.appdevforall.codeonthego.tooling.api.IToolingApiClient
import org.appdevforall.codeonthego.tooling.events.transform.TransformCountEvent
import org.appdevforall.codeonthego.tooling.impl.Main
import org.gradle.tooling.events.task.TaskStartEvent
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import org.appdevforall.codeonthego.tooling.events.ProgressEvent as IdeProgressEvent

class ForwardingProgressListenerTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val forwarded = mutableListOf<IdeProgressEvent>()
	private val client =
		mockk<IToolingApiClient>(relaxed = true).also { client ->
			every { client.onProgressEvent(any()) } answers { forwarded += firstArg<IdeProgressEvent>() }
		}

	// The poll the run's first event schedules; the test runs it by hand.
	private var poll: Runnable? = null
	private val schedule: (Long, Runnable) -> CompletableFuture<Unit> = { _, task ->
		poll = task
		CompletableFuture()
	}

	private lateinit var transforms: File
	private lateinit var listener: ForwardingProgressListener

	@Before
	fun setUp() {
		Main.setClientForTesting(client)
		transforms = File(tmp.root, "caches/9.6.1/transforms").apply { mkdirs() }
		File(transforms, ".internal").mkdir()
		File(transforms, "existing").mkdir()
		listener = ForwardingProgressListener(TransformCacheCounter(File(tmp.root, "caches"))::added, schedule)
	}

	@After
	fun tearDown() = Main.setClientForTesting(null)

	private fun addEntries(count: Int) = repeat(count) { File(transforms, "entry$it").mkdir() }

	private fun counts() = forwarded.filterIsInstance<TransformCountEvent>().map { it.count }

	@Test
	fun `transforms that add cache entries are reported with no transform events`() {
		listener.statusChanged(mockk<TaskStartEvent>(relaxed = true))
		addEntries(25)
		poll!!.run()
		addEntries(40)
		listener.flush()

		assertThat(counts()).containsExactly(25, 40).inOrder()
	}

	@Test
	fun `polling waits for the run's first event, and flush still sends the count`() {
		addEntries(5)

		assertThat(poll).isNull()
		listener.flush()
		assertThat(counts()).containsExactly(5)
	}

	@Test
	fun `a run that adds no cache entries reports no count`() {
		listener.statusChanged(mockk<TaskStartEvent>(relaxed = true))
		poll!!.run()
		listener.flush()

		assertThat(counts()).isEmpty()
	}

	@Test
	fun `other events still reach the client`() {
		listener.statusChanged(mockk<TaskStartEvent>(relaxed = true))

		assertThat(forwarded).hasSize(1)
		assertThat(forwarded.single()).isNotInstanceOf(TransformCountEvent::class.java)
	}
}
