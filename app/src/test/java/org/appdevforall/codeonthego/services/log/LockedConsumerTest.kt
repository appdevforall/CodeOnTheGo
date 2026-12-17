package org.appdevforall.codeonthego.services.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

	@Test
	fun `delivers while holding the lock, and releases it afterwards`() {
		val lock = ReentrantLock()
		var heldDuringDelivery = false
		val consumer: (String) -> Unit = { heldDuringDelivery = lock.isHeldByCurrentThread }
		val wrapper = lockedConsumer(lock) { consumer }

		wrapper("a")

		assertTrue("the consumer ran without the lock", heldDuringDelivery)
		assertFalse("the lock stayed held after delivery", lock.isLocked)
	}

	/**
	 * The old wrapper captured the consumer once, when it was created, which kept a cleared consumer
	 * reachable from a blocked log reader. This checks only that each call looks the consumer up; a
	 * wrapper that looked it up and then cached the result would still pass.
	 */
	@Test
	fun `looks the consumer up on every call, not once at creation`() {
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
