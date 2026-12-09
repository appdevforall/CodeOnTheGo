/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.itsaky.androidide.lsp.java.compiler

import com.itsaky.androidide.lsp.java.CompilationCancellationException
import com.itsaky.androidide.lsp.java.utils.CancelChecker.Companion.isCancelled
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Runs a compiler's work under [lock]. Compilers that share a file manager share its lock (ADFA-7537), so their
 * compiles take turns; a task built without one gets a lock of its own.
 */
class SynchronizedTask(
	@PublishedApi internal val lock: ReentrantLock = ReentrantLock(),
) {

	@Volatile
	@PublishedApi
	internal var isCompiling = false

	// How many of this task's callers hold [lock]. [isBusy] reads this rather than the lock, which another compiler
	// sharing it may hold.
	@PublishedApi
	internal val holds = AtomicInteger()

	@PublishedApi
	internal var task: CompileTask? = null
		private set

	companion object {

		@PublishedApi
		internal val log = LoggerFactory.getLogger(SynchronizedTask::class.java)
	}

	@PublishedApi
	internal fun acquire() {
		try {
			lock.lockInterruptibly()
		} catch (e: InterruptedException) {
			throw CompilationCancellationException(e)
		}
		holds.incrementAndGet()
	}

	@PublishedApi
	internal fun release() {
		holds.decrementAndGet()
		lock.unlock()
	}

	inline fun run(crossinline taskConsumer: (CompileTask) -> Unit) {
		acquire()
		try {
			taskConsumer(task!!)
		} catch (err: Throwable) {
			if (!isCancelled(err)) {
				log.error("An error occurred while working with compilation task", err)
			}
			throw err
		} finally {
			release()
		}
	}

	inline fun <T : Any?> get(crossinline action: (CompileTask) -> T): T {
		acquire()
		return try {
			action(task!!)
		} catch (err: Throwable) {
			if (!isCancelled(err)) {
				log.error("An error occurred while working with compilation task", err)
			}
			throw err
		} finally {
			release()
		}
	}

	fun post(action: Runnable) = post { action.run() }

	inline fun post(action: () -> Unit) {
		acquire()
		isCompiling = true
		try {
			if (task != null) {
				task!!.close()
			}
			action()
		} catch (err: Throwable) {
			if (!isCancelled(err)) {
				log.error("An error occurred", err)
			}
			throw err
		} finally {
			release()
			isCompiling = false
		}
	}

	fun setTask(task: CompileTask?) {
		this.task = task
	}

	/** Whether this task is compiling or in use. Says nothing of other compilers sharing [lock]. */
	@get:Synchronized
	val isBusy: Boolean
		get() = isCompiling || holds.get() > 0

	/**
	 * **FOR INTERNAL USE ONLY!**
	 */
	fun logStats() {
		log.warn(
			"[SynchronizedTask] isCompiling={} holds={} lockHeld={} queuedLength={}",
			isCompiling,
			holds.get(),
			lock.isLocked,
			lock.queueLength,
		)
	}
}
