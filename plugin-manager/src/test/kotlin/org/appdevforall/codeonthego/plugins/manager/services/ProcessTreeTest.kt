package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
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

	/** [real], counting the calls that stop it through [Process] rather than a signal. */
	private class Counting(
		private val real: Process,
	) : Process() {
		var destroys = 0
		var forcibleDestroys = 0

		override fun getOutputStream(): OutputStream = real.outputStream

		override fun getInputStream(): InputStream = real.inputStream

		override fun getErrorStream(): InputStream = real.errorStream

		override fun waitFor(): Int = real.waitFor()

		override fun waitFor(
			timeout: Long,
			unit: TimeUnit,
		): Boolean = real.waitFor(timeout, unit)

		override fun exitValue(): Int = real.exitValue()

		override fun isAlive(): Boolean = real.isAlive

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
	 * only, then failing with [failure]: by default an EMFILE that starts once kill() has checked the
	 * root. The signaller sends nothing, so only a stop through [Process] ends the sleep.
	 */
	private fun withRootStatFailing(
		goodReads: Int = 1,
		failure: () -> IOException = { IOException("EMFILE") },
		block: (process: Counting, root: ProcessTree.Proc) -> Unit,
	) {
		val realStat = ProcessTree.statText
		val process = ProcessBuilder("sleep", "30").start()
		try {
			val root = checkNotNull(ProcessTree.rootOf(process)) { "no root for $process" }
			val reads = AtomicInteger()
			ProcessTree.statText = { pid ->
				if (pid == root.pid && reads.incrementAndGet() > goodReads) throw failure() else realStat(pid)
			}
			block(Counting(process), root)
		} finally {
			ProcessTree.statText = realStat
			process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
		}
	}

	@Test
	fun `a root whose stat fails only when SIGTERM is sent is still stopped at once`() {
		withRootStatFailing { process, root ->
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
		withRootStatFailing { process, root ->
			val start = System.nanoTime()
			val stopped = ProcessTree.kill(process, root, listOf(root), graceMs = 0) { _, _ -> }
			val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

			assertThat(stopped).isTrue()
			assertWithMessage("Process.destroyForcibly() calls").that(process.forcibleDestroys).isEqualTo(1)
			// Skipped, the root would be destroyed only after the 2 s wait for it to exit.
			assertWithMessage("ms to kill the root").that(ms).isLessThan(1_000L)
		}
	}

	// The sleep keeps running, so [Process.isAlive] stays true: it stands for the moment between the
	// JVM reaping the root and marking it exited, when the root's pid may already be someone else's.
	private val gone = { FileNotFoundException("/proc/<pid>/stat (No such file or directory)") }

	@Test
	fun `a root with no proc entry when SIGTERM is sent is not destroyed`() {
		withRootStatFailing(failure = gone) { process, root ->
			ProcessTree.kill(process, root, listOf(root), graceMs = 100) { _, _ -> }

			assertWithMessage("Process.destroy() calls").that(process.destroys).isEqualTo(0)
		}
	}

	@Test
	fun `a root with no proc entry when kill starts counts as exited`() {
		withRootStatFailing(goodReads = 0, failure = gone) { process, root ->
			val stopped = ProcessTree.kill(process, root, listOf(root), graceMs = 0) { _, _ -> }

			assertThat(stopped).isFalse()
			assertWithMessage("Process.destroyForcibly() calls").that(process.forcibleDestroys).isEqualTo(0)
		}
	}

	/**
	 * Runs [block] with the root of `sh -c 'sleep 30 & echo $!; wait'`, the pid of its sleep, and the
	 * root's stat failing with [failure], by default an EMFILE.
	 */
	private fun withUnreadableRoot(
		failure: () -> IOException = { IOException("EMFILE") },
		block: (process: Process, root: ProcessTree.Proc, childPid: Long) -> Unit,
	) {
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

			ProcessTree.statText = { pid -> if (pid == root.pid) throw failure() else realStat(pid) }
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

	@Test
	fun `an unreadable root that has been reaped drops its children, which may be another process's`() {
		withUnreadableRoot { process, root, _ ->
			val tree = ProcessTree.snapshot(root, AliveAs(process, alive = false))

			assertThat(tree).containsExactly(root)
		}
	}

	@Test
	fun `a root with no proc entry drops its children even before the JVM marks it exited`() {
		withUnreadableRoot(failure = gone) { process, root, _ ->
			val tree = ProcessTree.snapshot(root, AliveAs(process, alive = true))

			assertThat(tree).containsExactly(root)
		}
	}
}
