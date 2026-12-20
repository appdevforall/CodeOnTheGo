package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.extensions.CommandResult
import org.appdevforall.codeonthego.plugins.extensions.CommandSpec
import org.appdevforall.codeonthego.plugins.services.CommandExecution
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** ADFA-7655: timeoutMs must stop a shell command that never exits. Needs a Linux host (sh, sleep, /proc). */
class IdeCommandServiceImplTimeoutTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val strayPids = mutableListOf<Long>()

	@Before
	fun requireLinux() {
		assumeTrue("needs /proc", File("/proc/self/stat").exists())
	}

	// Only a pid that still runs sleep is ours; anything else may be a reused pid.
	@After
	fun killStrays() {
		strayPids
			.filter { runCatching { File("/proc/$it/cmdline").readText().contains("sleep") }.getOrDefault(false) }
			.forEach { ProcessBuilder("kill", "-9", it.toString()).start().waitFor() }
	}

	private val service by lazy {
		IdeCommandServiceImpl(
			pluginId = "test.plugin",
			permissions = setOf(PluginPermission.SYSTEM_COMMANDS),
			projectRootProvider = { tmp.root },
			appFilesDir = tmp.newFolder("files"),
		)
	}

	private val pidFile by lazy { File(tmp.root, "pid") }
	private val rootPidFile by lazy { File(tmp.root, "root-pid") }
	private val readyFile by lazy { File(tmp.root, "ready") }

	private fun sh(
		script: String,
		timeoutMs: Long,
	): CommandExecution = service.executeCommand(CommandSpec.ShellCommand("sh", listOf("-c", script)), timeoutMs)

	private fun timed(block: suspend () -> CommandResult): Pair<CommandResult, Long> {
		val start = System.currentTimeMillis()
		val result = runBlocking { block() }
		return result to System.currentTimeMillis() - start
	}

	private fun hasLine(file: File) =
		file
			.takeIf { it.exists() }
			?.readText()
			.orEmpty()
			.endsWith("\n")

	/** Reads the pid the script wrote to [file], once [startReady] has seen it, and registers it for cleanup. */
	private fun readPid(file: File = pidFile): Long =
		file
			.readText()
			.trim()
			.toLong()
			.also { strayPids += it }

	/**
	 * Starts a command with [start], passing it a timeout, and waits until every file in [ready] holds a
	 * whole line. On a loaded host the timeout can kill sh before it gets that far; then the attempt is
	 * repeated with the timeout doubled, so the usual run stays fast. An attempt that is neither ready
	 * nor finished after [READY_DEADLINE_MS] (a cancel test's long timeout) is cancelled and fails the
	 * test. Returns the execution and the timeout it was given.
	 */
	private fun startReady(
		vararg ready: File,
		start: (timeoutMs: Long) -> CommandExecution,
	): Pair<CommandExecution, Long> {
		var timeoutMs = 500L
		repeat(READY_ATTEMPTS) {
			ready.forEach { it.delete() }
			val execution = start(timeoutMs)
			val isReady =
				runBlocking {
					val result = async { execution.await() }
					val deadline = System.currentTimeMillis() + READY_DEADLINE_MS
					while (!ready.all(::hasLine) && !result.isCompleted) {
						if (System.currentTimeMillis() > deadline) {
							execution.cancel()
							val missing = ready.filterNot(::hasLine).map { it.name }
							error("the script did not write $missing within ${READY_DEADLINE_MS}ms")
						}
						delay(20)
					}
					result.cancel()
					ready.all(::hasLine)
				}
			if (isReady) return execution to timeoutMs
			// A pid written before the kill may name a sleep still running.
			ready.filter(::hasLine).forEach { runCatching { readPid(it) } }
			runBlocking { execution.await() }
			timeoutMs *= 2
		}
		error("the script never got ready, even with a ${timeoutMs / 2}ms timeout")
	}

	// A zombie has exited; it only waits for its parent (or init) to reap it.
	private fun isAlive(pid: Long): Boolean {
		val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return false
		val state = stat.substring(stat.lastIndexOf(')') + 2).first()
		return state != 'Z' && state != 'X'
	}

	private fun awaitCondition(
		timeoutMs: Long,
		condition: () -> Boolean,
	): Boolean {
		val deadline = System.currentTimeMillis() + timeoutMs
		while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
		return condition()
	}

	private fun assertTimedOut(
		result: CommandResult,
		timeoutMs: Long,
	) {
		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		result as CommandResult.Failure
		assertThat(result.error).isEqualTo("Command timed out after ${timeoutMs}ms")
		assertThat(result.exitCode).isEqualTo(-1)
	}

	@Test
	fun `a hung command is killed when timeoutMs passes`() {
		val (execution, timeoutMs) = startReady(pidFile) { sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", it) }
		val pid = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result, timeoutMs)
		assertThat(elapsed).isLessThan(8_000L)
		assertThat(isAlive(pid)).isFalse()
		// onComplete runs just after the result completes.
		assertThat(awaitCondition(1_000) { service.getRunningCommandCount() == 0 }).isTrue()
	}

	@Test
	fun `a timeout kills a background child of the command`() {
		val (execution, timeoutMs) = startReady(pidFile) { sh("sleep 30 & echo \$! > ${pidFile.absolutePath}; wait", it) }
		val grandchild = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result, timeoutMs)
		assertThat(elapsed).isLessThan(8_000L)
		assertThat(awaitCondition(1_000) { !isAlive(grandchild) }).isTrue()
	}

	@Test
	fun `a timeout kills the foreground child of a shell script`() {
		// The outer sh cannot exec the inner one, which is followed by another command.
		val inner = "echo \\\$\\\$ > ${pidFile.absolutePath}; exec sleep 30"
		val (execution, timeoutMs) = startReady(pidFile) { sh("sh -c \"$inner\"; echo after", it) }
		val grandchild = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result, timeoutMs)
		assertThat(result.let { it as CommandResult.Failure }.stdout).doesNotContain("after")
		assertThat(elapsed).isLessThan(8_000L)
		assertThat(awaitCondition(1_000) { !isAlive(grandchild) }).isTrue()
	}

	@Test
	fun `a timeout completes even when a process outside the tree keeps the output pipes open`() {
		// The subshell exits at once, so sleep is reparented away from the command's tree.
		val (execution, timeoutMs) =
			startReady(pidFile) { sh("( sleep 30 & echo \$! > ${pidFile.absolutePath} ); exec sleep 30", it) }
		readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result, timeoutMs)
		assertThat(elapsed).isLessThan(15_000L)
	}

	@Test
	fun `output a TERM handler writes during the grace period reaches the result`() {
		// The handler sleeps first, so the old destroy() right after SIGTERM had closed the pipes by
		// the time it printed.
		val script =
			"trap 'sleep 0.3; echo bye; echo bye-err >&2; exit 0' TERM; " +
				"echo > ${readyFile.absolutePath}; while :; do sleep 0.1; done"
		val (execution, timeoutMs) = startReady(readyFile) { sh(script, it) }

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result, timeoutMs)
		result as CommandResult.Failure
		assertThat(result.stdout).isEqualTo("bye\n")
		// sh may also report the sleep that SIGTERM killed ("Terminated").
		assertThat(result.stderr).contains("bye-err\n")
		assertThat(elapsed).isLessThan(8_000L)
	}

	@Test
	fun `a command that exits just after its timeout keeps its exit code and its children are still killed`() {
		val goFile = File(tmp.root, "go")
		val ready = listOf(rootPidFile, pidFile, readyFile)
		var readyAtTimeout = false
		// Lets the root exit, and waits for the JVM to reap it, after the snapshot but before the root
		// is checked and signalled: the race, made deterministic.
		val racingService =
			IdeCommandServiceImpl(
				pluginId = "test.plugin",
				permissions = setOf(PluginPermission.SYSTEM_COMMANDS),
				projectRootProvider = { tmp.root },
				appFilesDir = tmp.newFolder("racing-files"),
				afterTimeoutSnapshot = { process ->
					readyAtTimeout = ready.all(::hasLine)
					if (readyAtTimeout) {
						goFile.createNewFile()
						process.waitFor(5, TimeUnit.SECONDS)
					}
				},
			)
		val script =
			"echo \$\$ > ${rootPidFile.absolutePath}; sleep 30 & echo \$! > ${pidFile.absolutePath}; " +
				"echo > ${readyFile.absolutePath}; while [ ! -e ${goFile.absolutePath} ]; do sleep 0.02; done; exit 7"

		var timeoutMs = 500L
		var result: CommandResult
		while (true) {
			ready.forEach { it.delete() }
			goFile.delete()
			val execution = racingService.executeCommand(CommandSpec.ShellCommand("sh", listOf("-c", script)), timeoutMs)
			result = runBlocking { execution.await() }
			listOf(rootPidFile, pidFile).filter(::hasLine).forEach { readPid(it) }
			// On a loaded host the timeout can come before the script is ready; try a longer one.
			if (readyAtTimeout || timeoutMs >= 4_000) break
			timeoutMs *= 2
		}

		assertThat(readyAtTimeout).isTrue()
		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		result as CommandResult.Failure
		assertThat(result.error).isNull()
		assertThat(result.exitCode).isEqualTo(7)
		assertThat(awaitCondition(5_000) { !isAlive(readPid(pidFile)) }).isTrue()
	}

	@Test
	fun `a timeout still stops the command when the root's stat cannot be read`() {
		val realStat = ProcessTree.statText
		val rootPid = AtomicLong(-1)
		val snapshotAt = AtomicLong(0)
		// From just after the snapshot, /proc fails for the root, as with EMFILE, while it still runs.
		ProcessTree.statText = { pid -> if (pid == rootPid.get()) throw IOException("EMFILE") else realStat(pid) }
		try {
			val unreadableService =
				IdeCommandServiceImpl(
					pluginId = "test.plugin",
					permissions = setOf(PluginPermission.SYSTEM_COMMANDS),
					projectRootProvider = { tmp.root },
					appFilesDir = tmp.newFolder("unreadable-files"),
					afterTimeoutSnapshot = {
						snapshotAt.set(System.nanoTime())
						if (hasLine(rootPidFile)) rootPid.set(rootPidFile.readText().trim().toLong())
					},
				)
			val spec = CommandSpec.ShellCommand("sh", listOf("-c", "echo \$\$ > ${rootPidFile.absolutePath}; exec sleep 30"))
			var timeoutMs = 500L
			var result: CommandResult?
			var stopMs: Long
			while (true) {
				rootPidFile.delete()
				rootPid.set(-1)
				val execution = unreadableService.executeCommand(spec, timeoutMs)
				result = runBlocking { withTimeoutOrNull(15_000) { execution.await() } }
				stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - snapshotAt.get())
				if (hasLine(rootPidFile)) readPid(rootPidFile)
				if (result == null) {
					// Never stopped: the assertion below fails. Cancel it so it does not outlive the test.
					execution.cancel()
					break
				}
				// A timeout that came before sh wrote its pid leaves /proc readable, and tests nothing;
				// on a loaded host, try a longer one.
				if (rootPid.get() != -1L || timeoutMs >= 4_000) break
				timeoutMs *= 2
			}
			assertWithMessage("the command was never stopped").that(result).isNotNull()
			assertWithMessage("sh never wrote its pid, even with a ${timeoutMs}ms timeout").that(hasLine(rootPidFile)).isTrue()
			val pid = readPid(rootPidFile)

			assertWithMessage("root pid seen at the timeout").that(rootPid.get()).isEqualTo(pid)
			assertTimedOut(result!!, timeoutMs)
			assertThat(isAlive(pid)).isFalse()
			// The root is stopped through Process.destroy() at once. Without the isAlive fallback in
			// kill() the root counts as exited and awaitExit() stops it 2 s later; without destroyRoot
			// it waits out the 2 s grace and then up to 2 s in waitQuietly for the root to exit. Both
			// still time out, so only the time tells them apart.
			assertWithMessage("ms from the timeout's snapshot to the result").that(stopMs).isLessThan(1_000L)
		} finally {
			ProcessTree.statText = realStat
		}
	}

	@Test
	fun `a command that finishes in time still succeeds with its output`() {
		val (result, _) = timed { sh("echo hello; echo oops >&2", timeoutMs = 5_000).await() }

		assertThat(result).isInstanceOf(CommandResult.Success::class.java)
		result as CommandResult.Success
		assertThat(result.exitCode).isEqualTo(0)
		assertThat(result.stdout).isEqualTo("hello\n")
		assertThat(result.stderr).isEqualTo("oops\n")
	}

	@Test
	fun `a command that fails in time reports its exit code`() {
		val (result, _) = timed { sh("exit 3", timeoutMs = 5_000).await() }

		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		assertThat((result as CommandResult.Failure).exitCode).isEqualTo(3)
	}

	@Test
	fun `cancel stops a running command`() {
		val (execution, _) = startReady(pidFile) { sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 60_000) }
		val pid = readPid()

		execution.cancel()
		val (result, elapsed) = timed { execution.await() }

		assertThat(result).isInstanceOf(CommandResult.Cancelled::class.java)
		assertThat(elapsed).isLessThan(8_000L)
		assertThat(awaitCondition(3_000) { !isAlive(pid) }).isTrue()
		assertThat(service.getRunningCommandCount()).isEqualTo(0)
	}

	@Test
	fun `cancel kills a background child of the command`() {
		val (execution, _) = startReady(pidFile) { sh("sleep 30 & echo \$! > ${pidFile.absolutePath}; wait", timeoutMs = 60_000) }
		val grandchild = readPid()

		execution.cancel()

		assertThat(runBlocking { execution.await() }).isInstanceOf(CommandResult.Cancelled::class.java)
		assertThat(awaitCondition(3_000) { !isAlive(grandchild) }).isTrue()
	}

	@Test
	fun `cancel during the timeout grace period still kills children that ignore SIGTERM`() {
		// The root dies on SIGTERM, so its children are reparented; the subshell ignores SIGTERM and sleep
		// inherits that. The subshell writes [readyFile] only once its trap is set.
		val script =
			"echo \$\$ > ${rootPidFile.absolutePath}; " +
				"( trap '' TERM; echo > ${readyFile.absolutePath}; exec sleep 30 ) & echo \$! > ${pidFile.absolutePath}; wait"
		val (execution, _) = startReady(rootPidFile, pidFile, readyFile) { sh(script, it) }
		val root = readPid(rootPidFile)
		val grandchild = readPid()

		// Inside the 2 s grace that follows the SIGTERM sent at the timeout.
		assertThat(awaitCondition(10_000) { !isAlive(root) }).isTrue()
		Thread.sleep(200)
		execution.cancel()
		runBlocking { execution.await() }

		assertThat(awaitCondition(5_000) { !isAlive(grandchild) }).isTrue()
	}

	private companion object {
		const val READY_ATTEMPTS = 4
		const val READY_DEADLINE_MS = 10_000L
	}
}
