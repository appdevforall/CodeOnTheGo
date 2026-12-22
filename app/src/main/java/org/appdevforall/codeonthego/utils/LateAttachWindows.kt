package org.appdevforall.codeonthego.utils

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counts direct-debug launches whose app may still attach late. The editor keeps the debugger
 * service bound while any is open (ADFA-7162).
 */
internal class LateAttachWindows {
	private val open = AtomicInteger()

	val isOpen: Boolean
		get() = open.get() > 0

	/** Opens a window and returns its close. Closing twice closes it once. */
	fun open(): () -> Unit {
		open.incrementAndGet()
		val closed = AtomicBoolean()
		return { if (closed.compareAndSet(false, true)) open.decrementAndGet() }
	}
}
