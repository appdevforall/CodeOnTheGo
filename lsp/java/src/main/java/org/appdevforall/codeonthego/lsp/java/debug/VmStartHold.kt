package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.event.EventSet
import org.slf4j.LoggerFactory

/**
 * The event set a VM started with under `suspend=y`, held until the client has set its
 * breakpoints.
 *
 * [hold] comes from the event thread and [release] from the client, in either order: the client
 * can finish before the start event is read. Whichever comes second resumes the set, so it is
 * resumed exactly once. A VM sends one start event; a set held after [release] runs at once.
 */
internal class VmStartHold {
	private var held: EventSet? = null
	private var released = false

	companion object {
		private val logger = LoggerFactory.getLogger(VmStartHold::class.java)
	}

	fun hold(set: EventSet) {
		val resumeNow =
			synchronized(this) {
				if (!released) {
					held = set
				}
				released
			}

		if (resumeNow) {
			resume(set)
		}
	}

	fun release() {
		val set =
			synchronized(this) {
				if (released) {
					return
				}
				released = true
				held.also { held = null }
			}

		set?.let(::resume)
	}

	private fun resume(set: EventSet) {
		try {
			logger.info("resuming VM held at its start")
			set.resume()
		} catch (e: VMDisconnectedException) {
			logger.debug("VM disconnected while held at its start", e)
		}
	}
}
