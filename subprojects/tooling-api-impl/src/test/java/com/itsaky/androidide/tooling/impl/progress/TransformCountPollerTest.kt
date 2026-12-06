package com.itsaky.androidide.tooling.impl.progress

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CompletableFuture

class TransformCountPollerTest {
	private var count = 0
	private val sent = mutableListOf<Int>()
	private var poll: Runnable? = null
	private val future = CompletableFuture<Unit>()
	private var schedules = 0

	private val poller =
		TransformCountPoller(
			countAdded = { count },
			send = { sent += it },
			schedule = { _, task ->
				schedules++
				poll = task
				future
			},
		)

	@Test
	fun `each poll sends the count when it rose`() {
		poller.start()
		count = 3
		poll!!.run()
		poll!!.run()
		count = 10
		poll!!.run()

		assertThat(sent).containsExactly(3, 10).inOrder()
	}

	@Test
	fun `a count that falls is not sent`() {
		poller.start()
		count = 8
		poll!!.run()
		count = 6
		poll!!.run()
		poller.stop()

		assertThat(sent).containsExactly(8)
	}

	@Test
	fun `stop sends the last count and cancels polling`() {
		poller.start()
		count = 4
		poll!!.run()
		count = 9
		poller.stop()

		assertThat(sent).containsExactly(4, 9).inOrder()
		assertThat(future.isCancelled).isTrue()
	}

	@Test
	fun `a poll after stop sends nothing`() {
		poller.start()
		poller.stop()
		count = 5
		poll!!.run()

		assertThat(sent).isEmpty()
	}

	@Test
	fun `start schedules once, and not after stop`() {
		poller.start()
		poller.start()
		poller.stop()
		poller.start()

		assertThat(schedules).isEqualTo(1)
	}

	@Test
	fun `a failing count is logged and polling goes on`() {
		var fail = true
		val failing =
			TransformCountPoller(
				countAdded = { if (fail) error("unreadable cache") else 2 },
				send = { sent += it },
				schedule = { _, task ->
					poll = task
					future
				},
			)
		failing.start()
		poll!!.run()
		fail = false
		poll!!.run()

		assertThat(sent).containsExactly(2)
	}
}
