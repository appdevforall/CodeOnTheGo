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

/** ADFA-7655: timeoutMs must stop a shell command that never exits. Needs a POSIX host (sh, sleep). */
class IdeCommandServiceImplTimeoutTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val strayPids = mutableListOf<Long>()

	@After
	fun killStrays() {
		strayPids.forEach { ProcessBuilder("kill", "-9", it.toString()).start().waitFor() }
	}

	private val service by lazy {
		IdeCommandServiceImpl(
			pluginId = "test.plugin",
			permissions = setOf(PluginPermission.SYSTEM_COMMANDS),
			projectRootProvider = { tmp.root },
			appFilesDir = tmp.newFolder("files"),
		)
	}

	private fun sh(
		script: String,
		timeoutMs: Long,
	): CommandExecution = service.executeCommand(CommandSpec.ShellCommand("sh", listOf("-c", script)), timeoutMs)

	private fun timed(block: suspend () -> CommandResult): Pair<CommandResult, Long> {
		val start = System.currentTimeMillis()
		val result = runBlocking { block() }
		return result to System.currentTimeMillis() - start
	}

	private fun readPid(file: File): Long {
		val deadline = System.currentTimeMillis() + 5_000
		while (System.currentTimeMillis() < deadline) {
			file
				.takeIf { it.exists() }
				?.readText()
				?.trim()
				?.toLongOrNull()
				?.let { return it }
			Thread.sleep(20)
		}
		error("pid file ${file.name} never written")
	}

	private fun isAlive(pid: Long) = File("/proc/$pid").exists()

	@Test
	fun `a hung command is killed when timeoutMs passes`() {
		val pidFile = File(tmp.root, "pid")
		val execution = sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 500)
		val pid = readPid(pidFile)
		strayPids += pid

		val (result, elapsed) = timed { execution.await() }

		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		assertThat((result as CommandResult.Failure).error).startsWith("Command timed out after 500ms")
		assertThat(result.exitCode).isEqualTo(-1)
		assertThat(elapsed).isLessThan(3_000L)
		assertThat(isAlive(pid)).isFalse()
		assertThat(service.isCommandRunning(execution.executionId)).isFalse()
	}

	@Test
	fun `a timeout completes even when a grandchild keeps the output pipes open`() {
		val pidFile = File(tmp.root, "pid")
		val execution = sh("sleep 30 & echo \$! > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 500)
		strayPids += readPid(pidFile)

		val (result, elapsed) = timed { execution.await() }

		assertThat(result).isInstanceOf(CommandResult.Failure::class.java)
		assertThat((result as CommandResult.Failure).error).startsWith("Command timed out after 500ms")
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
		val pidFile = File(tmp.root, "pid")
		val execution = sh("echo \$\$ > ${pidFile.absolutePath}; exec sleep 30", timeoutMs = 60_000)
		val pid = readPid(pidFile)
		strayPids += pid

		execution.cancel()
		val (result, elapsed) = timed { execution.await() }

		assertThat(result).isInstanceOf(CommandResult.Cancelled::class.java)
		assertThat(elapsed).isLessThan(3_000L)
		val deadline = System.currentTimeMillis() + 3_000
		while (isAlive(pid) && System.currentTimeMillis() < deadline) Thread.sleep(20)
		assertThat(isAlive(pid)).isFalse()
		assertThat(service.getRunningCommandCount()).isEqualTo(0)
	}
}
