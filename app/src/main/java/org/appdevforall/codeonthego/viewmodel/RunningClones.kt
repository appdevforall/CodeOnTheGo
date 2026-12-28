package org.appdevforall.codeonthego.viewmodel

import kotlinx.coroutines.CompletableDeferred
import org.appdevforall.codeonthego.utils.WipeProjectScope
import java.io.File

/**
 * The clones running in this process (ADFA-6510). Turning Instant Wipe on stops those that a wipe
 * would leave ([WipeProjectScope]): each then deletes what it had written.
 */
internal object RunningClones {
	class Clone(
		val url: String,
		val dir: File,
		private val onStop: () -> Unit = {},
	) {
		@Volatile var stopped = false
			private set

		/** Completes once the clone has ended and, when stopped, deleted what it wrote. */
		val ended = CompletableDeferred<Unit>()

		/**
		 * Stops the clone, and runs [onStop] at once on a thread of its own: a stalled transfer never
		 * reaches its next read, so what it has written already must not wait for it to end.
		 */
		internal fun stop() {
			if (stopped) return
			stopped = true
			Thread({ runCatching(onStop) }, "StopClone").start()
		}
	}

	private val running = mutableSetOf<Clone>()

	/**
	 * Lists a clone as it starts. One [allowed] refuses starts stopped: the clone screen refuses a folder
	 * a wipe would leave while Instant Wipe is on, but Instant Wipe may have been turned on since.
	 * [onStop] deletes what the clone has written so far.
	 */
	fun start(
		url: String,
		dir: File,
		allowed: (File) -> Boolean,
		onStop: () -> Unit = {},
	): Clone =
		Clone(url, dir, onStop).also {
			synchronized(this) {
				running += it
				if (!allowed(dir)) it.stop()
			}
		}

	/**
	 * Takes [clone] off the list as it ends. Returns whether it was stopped, in which case its work must
	 * go whether it finished or not; once off the list, nothing can stop it any more.
	 */
	fun end(clone: Clone): Boolean =
		synchronized(this) {
			running -= clone
			clone.stopped
		}

	/** Stops every clone running where a wipe would leave it, [root] being the projects folder, and returns them. */
	fun stopOutside(root: File): List<Clone> =
		synchronized(this) {
			running.filter { !WipeProjectScope.isCovered(it.dir, root) }.onEach { it.stop() }
		}
}
