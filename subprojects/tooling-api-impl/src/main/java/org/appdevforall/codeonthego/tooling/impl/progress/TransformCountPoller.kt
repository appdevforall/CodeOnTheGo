package org.appdevforall.codeonthego.tooling.impl.progress

import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Sends the transform count every [periodMs] while it rises, from [start] until [stop], which sends
 * the last count (ADFA-7442). A count never goes back down.
 */
internal class TransformCountPoller(
	private val countAdded: () -> Int,
	private val send: (count: Int) -> Unit,
	private val schedule: (periodMs: Long, task: Runnable) -> Future<*> = sharedTimer,
	private val periodMs: Long = 500L,
) {
	private val lock = Any()

	// Guarded by lock.
	private var sentCount = 0
	private var polling: Future<*>? = null
	private var isStopped = false

	// Read without the lock: start() runs on every Gradle progress event, and a poll holds the lock while it counts and sends.
	@Volatile
	private var startDone = false

	/** Starts polling; later calls do nothing. */
	fun start() {
		if (startDone) return
		synchronized(lock) {
			if (!isStopped && polling == null) polling = schedule(periodMs, Runnable { poll() })
			startDone = true
		}
	}

	/** Stops polling and sends the last count if it rose; later calls do nothing. */
	fun stop() {
		synchronized(lock) {
			if (isStopped) return
			isStopped = true
			polling?.cancel(false)
			polling = null
			sendIfRisen()
		}
	}

	private fun poll() {
		// A periodic task that throws is never run again.
		try {
			synchronized(lock) {
				if (!isStopped) sendIfRisen()
			}
		} catch (err: Exception) {
			log.warn("Could not send the transform count", err)
		}
	}

	private fun sendIfRisen() {
		val count = countAdded()
		if (count <= sentCount) return
		sentCount = count
		send(count)
	}

	companion object {
		private val log = LoggerFactory.getLogger(TransformCountPoller::class.java)

		private val timer: ScheduledExecutorService by lazy {
			Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "TransformCountPoller").apply { isDaemon = true } }
		}

		val sharedTimer: (periodMs: Long, task: Runnable) -> Future<*> = { periodMs, task ->
			timer.scheduleWithFixedDelay(task, periodMs, periodMs, TimeUnit.MILLISECONDS)
		}
	}
}
