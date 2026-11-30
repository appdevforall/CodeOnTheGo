package com.itsaky.androidide.services.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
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
		// Held by nothing at all, so it is cleared by any collection that would clear an unheld owner.
		val control = WeakReference(Any())

		// The wrapper stays strongly reachable, as it does in a log reader blocked on its next line.
		for (attempt in 1..20) {
			if (control.get() == null) break
			System.gc()
			Thread.sleep(50)
		}
		// No collection ran, so the test can't tell whether the owner is held: skip rather than fail.
		assumeTrue("no garbage collection happened during the test", control.get() == null)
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
