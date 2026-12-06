package com.itsaky.androidide.tooling.impl.progress

import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** At most one transform count per [intervalMs] (ADFA-7442); [flush] sends what is held and stops later sends. */
internal class TransformCountThrottle(
	private val send: (count: Int) -> Unit,
	private val nowMs: () -> Long = systemClock,
	private val schedule: (delayMs: Long, task: Runnable) -> Future<*> = sharedTimer,
	private val intervalMs: Long = 500L,
) {
	private val lock = Any()

	// Guarded by lock.
	private var count = 0
	private var sentCount = 0
	private var lastSendMs = 0L
	private var hasSent = false
	private var pending: Future<*>? = null
	private var isClosed = false

	fun onTransformFinished() {
		synchronized(lock) {
			if (isClosed) return
			count++
			val now = nowMs()
			val sinceLastSend = now - lastSendMs
			if (hasSent && sinceLastSend < intervalMs) {
				if (pending == null) pending = schedule(intervalMs - sinceLastSend, Runnable { onTimer() })
				return
			}
			sendCount(now)
		}
	}

	fun flush() {
		synchronized(lock) {
			if (isClosed) return
			isClosed = true
			pending?.cancel(false)
			pending = null
			if (count != sentCount) sendCount(nowMs())
		}
	}

	private fun onTimer() {
		try {
			synchronized(lock) {
				pending = null
				if (isClosed || count == sentCount) return
				sendCount(nowMs())
			}
		} catch (err: Exception) {
			log.warn("Could not send the transform count", err)
		}
	}

	private fun sendCount(now: Long) {
		sentCount = count
		lastSendMs = now
		hasSent = true
		send(count)
	}

	companion object {
		private val log = LoggerFactory.getLogger(TransformCountThrottle::class.java)

		val systemClock: () -> Long = { System.nanoTime() / 1_000_000L }

		private val timer: ScheduledExecutorService by lazy {
			Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "TransformCountThrottle").apply { isDaemon = true } }
		}

		val sharedTimer: (delayMs: Long, task: Runnable) -> Future<*> = { delayMs, task ->
			timer.schedule(task, delayMs, TimeUnit.MILLISECONDS)
		}
	}
}
