package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** ADFA-7664: [ProcessTree.snapshot] with the root's stat unreadable. Needs a Linux host (sh, sleep, /proc). */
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

			ProcessTree.statText = { pid -> if (pid == root.pid) throw IOException("EMFILE") else realStat(pid) }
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
}
