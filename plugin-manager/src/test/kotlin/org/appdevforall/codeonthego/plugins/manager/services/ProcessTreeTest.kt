package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** ADFA-7664: [ProcessTree.snapshot] and [ProcessTree.kill] with the root's stat unreadable. Needs a Linux host (sh, sleep, /proc). */
class ProcessTreeTest {
	@Before
	fun requireLinux() {
		assumeTrue("needs /proc", File("/proc/self/stat").exists())
	}

	/** [real], but with [isAlive] fixed, to stand for a root the JVM has or has not reaped. */
	private class AliveAs(
		private val real: Process,
		private val alive: Boolean,
	) : Process() {
		override fun getOutputStream(): OutputStream = real.outputStream

		override fun getInputStream(): InputStream = real.inputStream

		override fun getErrorStream(): InputStream = real.errorStream

		override fun waitFor(): Int = real.waitFor()

		override fun exitValue(): Int = real.exitValue()

		override fun destroy() = real.destroy()

		override fun isAlive(): Boolean = alive
	}

	/** [real], alive until [walked] is set, as a root reaped while [ProcessTree.snapshot] walks /proc. */
	private class ExitsOnceWalked(
		private val real: Process,
		private val walked: AtomicBoolean,
	) : Process() {
		override fun getOutputStream(): OutputStream = real.outputStream

		override fun getInputStream(): InputStream = real.inputStream

		override fun getErrorStream(): InputStream = real.errorStream

		override fun waitFor(): Int = real.waitFor()

		override fun waitFor(
			timeout: Long,
			unit: TimeUnit,
		): Boolean = !isAlive()

		override fun exitValue(): Int = real.exitValue()

		override fun destroy() = real.destroy()

		override fun isAlive(): Boolean = !walked.get()
	}

	/**
	 * [real], counting the calls that stop it through [Process] rather than a signal. With
	 * [exitsWhenWaited], the first timed wait reports it exited, as the JVM does once it has reaped a
	 * root whose stat could not be read; the real process keeps running, so only these calls stop it.
	 */
	private class Counting(
		private val real: Process,
		private val exitsWhenWaited: Boolean = false,
	) : Process() {
		var destroys = 0
		var forcibleDestroys = 0
		private var exited = false

		override fun getOutputStream(): OutputStream = real.outputStream

		override fun getInputStream(): InputStream = real.inputStream

		override fun getErrorStream(): InputStream = real.errorStream

		override fun waitFor(): Int = real.waitFor()

		override fun waitFor(
			timeout: Long,
			unit: TimeUnit,
		): Boolean {
			if (exitsWhenWaited) exited = true
			return exited || real.waitFor(timeout, unit)
		}

		override fun exitValue(): Int = real.exitValue()

		override fun isAlive(): Boolean = !exited && real.isAlive

		override fun destroy() {
			destroys++
			real.destroy()
		}

		override fun destroyForcibly(): Process {
			forcibleDestroys++
			real.destroyForcibly()
			return this
		}
	}

	/**
	 * Runs [block] with a running `sleep` as the root, its stat readable on the first [goodReads] reads
	 * only, as with an EMFILE that starts once kill() has checked the root. The signaller sends
	 * nothing, so only a stop through [Process] ends the sleep.
	 */
	private fun withRootUnreadableAfterFirstRead(
		goodReads: Int = 1,
		exitsWhenWaited: Boolean = false,
		block: (process: Counting, root: ProcessTree.Proc) -> Unit,
	) {
		val realStat = ProcessTree.statText
		val process = ProcessBuilder("sleep", "30").start()
		try {
			val root = checkNotNull(ProcessTree.rootOf(process)) { "no root for $process" }
			val reads = AtomicInteger()
			ProcessTree.statText = { pid ->
				if (pid == root.pid && reads.incrementAndGet() > goodReads) throw emfile(pid) else realStat(pid)
			}
			block(Counting(process, exitsWhenWaited), root)
		} finally {
			ProcessTree.statText = realStat
			process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
		}
	}

	@Test
	fun `a root whose stat fails only when SIGTERM is sent is still stopped at once`() {
		withRootUnreadableAfterFirstRead { process, root ->
			val start = System.nanoTime()
			val stopped = ProcessTree.kill(process, root, listOf(root), graceMs = 2_000) { _, _ -> }
			val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

			assertThat(stopped).isTrue()
			assertWithMessage("Process.destroy() calls").that(process.destroys).isEqualTo(1)
			// Skipped, the root would sit out the 2 s grace and the 2 s wait after SIGKILL.
			assertWithMessage("ms to stop the root").that(ms).isLessThan(1_000L)
		}
	}

	@Test
	fun `a root whose stat fails only when SIGKILL is sent is still killed at once`() {
		withRootUnreadableAfterFirstRead { process, root ->
			val start = System.nanoTime()
			val stopped = ProcessTree.kill(process, root, listOf(root), graceMs = 0) { _, _ -> }
			val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

			assertThat(stopped).isTrue()
			assertWithMessage("Process.destroyForcibly() calls").that(process.forcibleDestroys).isEqualTo(1)
			// Skipped, the root would be destroyed only after the 2 s wait for it to exit.
			assertWithMessage("ms to kill the root").that(ms).isLessThan(1_000L)
		}
	}

	@Test
	fun `an unreadable root that the JVM then reports exited is not destroyed`() {
		withRootUnreadableAfterFirstRead(exitsWhenWaited = true) { process, root ->
			ProcessTree.kill(process, root, listOf(root), graceMs = 100) { _, _ -> }

			// Its pid may already be another process's.
			assertWithMessage("Process.destroy() calls").that(process.destroys).isEqualTo(0)
			assertWithMessage("Process.destroyForcibly() calls").that(process.forcibleDestroys).isEqualTo(0)
		}
	}

	@Test
	fun `a root unreadable from the start that the JVM then reports exited counts as exited`() {
		withRootUnreadableAfterFirstRead(goodReads = 0, exitsWhenWaited = true) { process, root ->
			val stopped = ProcessTree.kill(process, root, listOf(root), graceMs = 0) { _, _ -> }

			assertThat(stopped).isFalse()
			assertWithMessage("Process.destroyForcibly() calls").that(process.forcibleDestroys).isEqualTo(0)
		}
	}

	/**
	 * Runs [block] with the root of `sh -c 'sleep 30 & echo $!; wait'`, the pid of its sleep, and the
	 * root's stat unreadable, as with EMFILE.
	 */
	private fun withUnreadableRoot(block: (process: Process, root: ProcessTree.Proc, childPid: Long) -> Unit) {
		val realStat = ProcessTree.statText
		val process = ProcessBuilder("sh", "-c", "sleep 30 & echo \$!; wait").start()
		var childPid = -1L
		try {
			val root = checkNotNull(ProcessTree.rootOf(process)) { "no root for $process" }
			childPid =
				process.inputStream
					.bufferedReader()
					.readLine()
					.trim()
					.toLong()
			assertThat(ProcessTree.descendants(root.pid).map { it.pid }).contains(childPid)

			ProcessTree.statText = { pid -> if (pid == root.pid) throw emfile(pid) else realStat(pid) }
			block(process, root, childPid)
		} finally {
			ProcessTree.statText = realStat
			if (childPid > 0) ProcessBuilder("kill", "-9", childPid.toString()).start().waitFor()
			process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
		}
	}

	@Test
	fun `an unreadable root that is still alive keeps its children`() {
		withUnreadableRoot { process, root, childPid ->
			val tree = ProcessTree.snapshot(root, AliveAs(process, alive = true))

			assertThat(tree.first()).isEqualTo(root)
			assertThat(tree.map { it.pid }).contains(childPid)
		}
	}

	/** Runs [block] with `/proc/<root pid>` absent, as once the root is reaped and no process holds its pid. */
	private fun withRootPidFree(
		root: ProcessTree.Proc,
		block: () -> Unit,
	) {
		val realExists = ProcessTree.procExists
		ProcessTree.procExists = { pid -> pid != root.pid && realExists(pid) }
		try {
			block()
		} finally {
			ProcessTree.procExists = realExists
		}
	}

	@Test
	fun `a root reaped during the walk whose pid is now free keeps its children`() {
		withUnreadableRoot { process, root, childPid ->
			// The sleep still runs; this stands for its root having exited during the walk and its pid freed.
			// It reads exited from the walk's first stat read on, so only a check made before the walk sees it alive.
			val walked = AtomicBoolean()
			val unreadable = ProcessTree.statText
			ProcessTree.statText = { pid ->
				walked.set(true)
				unreadable(pid)
			}
			withRootPidFree(root) {
				val tree = ProcessTree.snapshot(root, ExitsOnceWalked(process, walked))

				assertThat(tree.first()).isEqualTo(root)
				// It exited once the walk began: before it, its children would have moved to another parent.
				assertThat(tree.map { it.pid }).contains(childPid)
			}
		}
	}

	@Test
	fun `a root reaped before the walk drops its children even when its pid is now free`() {
		withUnreadableRoot { process, root, _ ->
			// Its pid may have been reused before the walk by a process that then exited too.
			withRootPidFree(root) {
				val tree = ProcessTree.snapshot(root, AliveAs(process, alive = false))

				assertThat(tree).containsExactly(root)
			}
		}
	}

	@Test
	fun `an unreadable root that has been reaped drops its children while its pid is held, as they may be another process's`() {
		withUnreadableRoot { process, root, _ ->
			val tree = ProcessTree.snapshot(root, AliveAs(process, alive = false))

			assertThat(tree).containsExactly(root)
		}
	}

	@Test
	fun `an unreadable root that the JVM then reports exited drops its children while its pid is held`() {
		withUnreadableRoot { process, root, _ ->
			val tree = ProcessTree.snapshot(root, Counting(process, exitsWhenWaited = true))

			assertThat(tree).containsExactly(root)
		}
	}

	// What opening /proc/<pid>/stat throws at the open-file limit: the same type as a missing file.
	private fun emfile(pid: Long) = FileNotFoundException("/proc/$pid/stat (Too many open files)")
}
