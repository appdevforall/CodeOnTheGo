package com.itsaky.androidide.tooling.impl.progress

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.tooling.api.IToolingApiClient
import com.itsaky.androidide.tooling.events.transform.TransformCountEvent
import com.itsaky.androidide.tooling.impl.Main
import io.mockk.every
import io.mockk.mockk
import org.gradle.tooling.events.task.TaskStartEvent
import org.gradle.tooling.events.transform.TransformFailureResult
import org.gradle.tooling.events.transform.TransformFinishEvent
import org.gradle.tooling.events.transform.TransformStartEvent
import org.gradle.tooling.events.transform.TransformSuccessResult
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CompletableFuture
import com.itsaky.androidide.tooling.events.ProgressEvent as IdeProgressEvent

class ForwardingProgressListenerTest {
	private val forwarded = mutableListOf<IdeProgressEvent>()
	private val client =
		mockk<IToolingApiClient>(relaxed = true).also { client ->
			every { client.onProgressEvent(any()) } answers { forwarded += firstArg<IdeProgressEvent>() }
		}

	// A frozen clock and a timer that never fires: every count after the first waits for flush().
	private val listener = ForwardingProgressListener(nowMs = { 0L }, schedule = { _, _ -> CompletableFuture<Unit>() })

	@Before
	fun setUp() = Main.setClientForTesting(client)

	@After
	fun tearDown() = Main.setClientForTesting(null)

	private fun finished(success: Boolean = true) =
		mockk<TransformFinishEvent>(relaxed = true).also { event ->
			every { event.result } returns
				if (success) mockk<TransformSuccessResult>(relaxed = true) else mockk<TransformFailureResult>(relaxed = true)
		}

	private fun counts() = forwarded.map { (it as TransformCountEvent).count }

	@Test
	fun `a thousand transform finishes are forwarded as two counts`() {
		repeat(1_000) { listener.statusChanged(finished()) }
		listener.flush()
		assertThat(counts()).containsExactly(1, 1_000).inOrder()
	}

	@Test
	fun `transform starts and failed transforms are not counted`() {
		listener.statusChanged(mockk<TransformStartEvent>(relaxed = true))
		listener.statusChanged(finished(success = false))
		listener.statusChanged(finished())
		listener.flush()
		assertThat(counts()).containsExactly(1)
	}

	@Test
	fun `non-transform events still reach the client`() {
		listener.statusChanged(mockk<TaskStartEvent>(relaxed = true))
		assertThat(forwarded).hasSize(1)
		assertThat(forwarded.single()).isNotInstanceOf(TransformCountEvent::class.java)
	}
}
