package com.itsaky.androidide.services.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.ref.WeakReference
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
	fun `a cleared consumer is not kept reachable by the wrapper`() {
		var current: ((String) -> Unit)? = null
		val owner = installConsumer { current = it }
		// Made while the consumer is set, as LogReceiverImpl makes it when a consumer arrives.
		val wrapper = lockedConsumer(ReentrantLock()) { current }

		current = null

		// The wrapper stays strongly reachable, as it does in a log reader blocked on its next line.
		repeat(10) {
			if (owner.get() == null) return@repeat
			System.gc()
			Thread.sleep(50)
		}
		assertNull("the wrapper still holds the cleared consumer's owner", owner.get())
		wrapper("ignored")
	}

	/** Installs a consumer that captures a new owner, standing in for the editor's view model. */
	private fun installConsumer(install: ((String) -> Unit) -> Unit): WeakReference<Any> {
		val owner = Any()
		install { line -> owner.hashCode() + line.length }
		return WeakReference(owner)
	}
}
