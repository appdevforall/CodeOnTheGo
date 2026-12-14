package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.extensions.CommandResult
import org.appdevforall.codeonthego.plugins.extensions.CommandSpec
import org.appdevforall.codeonthego.plugins.services.CommandExecution
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** ADFA-7655: timeoutMs must stop a shell command that never exits. Needs a Linux host (sh, sleep, /proc). */
class IdeCommandServiceImplTimeoutTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val strayPids = mutableListOf<Long>()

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

	private fun sh(
		script: String,
		timeoutMs: Long,
	): CommandExecution = service.executeCommand(CommandSpec.ShellCommand("sh", listOf("-c", script)), timeoutMs)

	private fun timed(block: suspend () -> CommandResult): Pair<CommandResult, Long> {
		val start = System.currentTimeMillis()
		val result = runBlocking { block() }
		return result to System.currentTimeMillis() - start
	}

	/** Waits for the script to write a whole line to [pidFile], and registers the pid for cleanup. */
	private fun readPid(): Long {
		val deadline = System.currentTimeMillis() + 5_000
		while (System.currentTimeMillis() < deadline) {
			val text = pidFile.takeIf { it.exists() }?.readText().orEmpty()
			if (text.endsWith("\n")) {
				return text.trim().toLong().also { strayPids += it }
			}
			Thread.sleep(20)
		}
		error("pid file never written")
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

	private fun assertTimedOut(result: CommandResult) {
		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		result as CommandResult.Failure
		assertThat(result.error).startsWith("Command timed out after 500ms")
		assertThat(result.exitCode).isEqualTo(-1)
	}

	@Test
	fun `a hung command is killed when timeoutMs passes`() {
		val execution = sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 500)
		val pid = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result)
		assertThat(elapsed).isLessThan(3_000L)
		assertThat(isAlive(pid)).isFalse()
		// onComplete runs just after the result completes.
		assertThat(awaitCondition(1_000) { service.getRunningCommandCount() == 0 }).isTrue()
	}

	@Test
	fun `a timeout kills a background child of the command`() {
		val execution = sh("sleep 30 & echo \$! > ${pidFile.absolutePath}; wait", timeoutMs = 500)
		val grandchild = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result)
		assertThat(elapsed).isLessThan(3_000L)
		assertThat(awaitCondition(1_000) { !isAlive(grandchild) }).isTrue()
	}

	@Test
	fun `a timeout kills the foreground child of a shell script`() {
		// The outer sh cannot exec the inner one, which is followed by another command.
		val inner = "echo \\\$\\\$ > ${pidFile.absolutePath}; exec sleep 30"
		val execution = sh("sh -c \"$inner\"; echo after", timeoutMs = 500)
		val grandchild = readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result)
		assertThat(result.let { it as CommandResult.Failure }.stdout).doesNotContain("after")
		assertThat(elapsed).isLessThan(3_000L)
		assertThat(awaitCondition(1_000) { !isAlive(grandchild) }).isTrue()
	}

	@Test
	fun `a timeout completes even when a process outside the tree keeps the output pipes open`() {
		// The subshell exits at once, so sleep is reparented away from the command's tree.
		val execution = sh("( sleep 30 & echo \$! > ${pidFile.absolutePath} ); exec sleep 30", timeoutMs = 500)
		readPid()

		val (result, elapsed) = timed { execution.await() }

		assertTimedOut(result)
		assertThat(elapsed).isLessThan(6_000L)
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
		val execution = sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 60_000)
		val pid = readPid()

		execution.cancel()
		val (result, elapsed) = timed { execution.await() }

		assertThat(result).isInstanceOf(CommandResult.Cancelled::class.java)
		assertThat(elapsed).isLessThan(3_000L)
		assertThat(awaitCondition(3_000) { !isAlive(pid) }).isTrue()
		assertThat(service.getRunningCommandCount()).isEqualTo(0)
	}

	@Test
	fun `cancel kills a background child of the command`() {
		val execution = sh("sleep 30 & echo \$! > ${pidFile.absolutePath}; wait", timeoutMs = 60_000)
		val grandchild = readPid()

		execution.cancel()

		assertThat(runBlocking { execution.await() }).isInstanceOf(CommandResult.Cancelled::class.java)
		assertThat(awaitCondition(3_000) { !isAlive(grandchild) }).isTrue()
	}
}
