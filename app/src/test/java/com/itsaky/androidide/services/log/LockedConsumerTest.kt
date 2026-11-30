package com.itsaky.androidide.services.log

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.locks.ReentrantLock

class LockedConsumerTest {
	@Test
	fun `delivers to the current consumer, and to none once it is cleared`() {
		val received = mutableListOf<String>()
		var current: ((String) -> Unit)? = { received += it }
		val wrapper = lockedConsumer(ReentrantLock()) { current }

		wrapper("a")
		current = null
		wrapper("b")

		assertEquals(listOf("a"), received)
	}

	/**
	 * A log reader keeps the wrapper it last called while it waits for the next line. The wrapper must
	 * hold no consumer of its own, only a way to look it up, or a cleared consumer stays reachable.
	 */
	@Test
	fun `looks the consumer up on every call instead of keeping it`() {
		var lookups = 0
		val wrapper =
			lockedConsumer<String>(ReentrantLock()) {
				lookups++
				null
			}
		assertEquals("the wrapper looked the consumer up before being called", 0, lookups)

		wrapper("a")
		wrapper("b")

		assertEquals(2, lookups)
	}
}
