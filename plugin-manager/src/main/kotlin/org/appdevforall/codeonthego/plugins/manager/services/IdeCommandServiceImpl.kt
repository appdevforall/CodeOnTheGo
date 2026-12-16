package org.appdevforall.codeonthego.plugins.manager.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.plugins.extensions.CommandOutput
import org.appdevforall.codeonthego.plugins.extensions.CommandResult
import org.appdevforall.codeonthego.plugins.extensions.CommandSpec
import org.appdevforall.codeonthego.plugins.services.CommandExecution
import org.appdevforall.codeonthego.plugins.services.IdeCommandService
import org.appdevforall.codeonthego.utils.TermuxProcessEnvironment
import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.InvalidPathException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class IdeCommandServiceImpl internal constructor(
	private val pluginId: String,
	private val permissions: Set<PluginPermission>,
	private val projectRootProvider: () -> File?,
	private val appFilesDir: File,
	private val gradleTaskRunner: GradleTaskRunner = GradleTaskRunner(IdeBuildServiceImpl.getInstance()::startTasks),
	// For tests: runs between a timed-out command's tree snapshot and the check whether its root still runs.
	private val afterTimeoutSnapshot: (Process) -> Unit = {},
) : IdeCommandService {
	private val runningCommands = ConcurrentHashMap<String, RunningCommand>()

	override fun executeCommand(
		spec: CommandSpec,
		timeoutMs: Long,
	): CommandExecution {
		requirePermission()
		requireConcurrencyLimit()

		val executionId = "$pluginId-${UUID.randomUUID()}"
		val execution =
			when (spec) {
				// Through the tooling server, never ./gradlew: a second daemon doubles Gradle's memory
				// on the device, and its output would never reach the Build Output pane.
				is CommandSpec.GradleTask -> {
					GradleTaskExecution(executionId, spec, gradleTaskRunner, timeoutMs)
				}

				is CommandSpec.ShellCommand -> {
					val workDir =
						try {
							resolvePluginWorkingDirectory(pluginId, projectRootProvider(), spec.workingDirectory)
						} catch (e: InvalidPathException) {
							return RejectedCommandExecution(executionId, "Invalid working directory: ${e.message}")
						} catch (e: IOException) {
							return RejectedCommandExecution(executionId, "Invalid working directory: ${e.message}")
						}
					val processBuilder =
						try {
							shellProcess(spec, workDir)
						} catch (e: IllegalArgumentException) {
							return RejectedCommandExecution(executionId, "Invalid environment: ${e.message}")
						}
					CommandExecutionImpl(executionId, processBuilder, timeoutMs, afterTimeoutSnapshot)
				}
			}
		runningCommands[executionId] = execution
		execution.start { runningCommands.remove(executionId) }
		return execution
	}

	private fun shellProcess(
		spec: CommandSpec.ShellCommand,
		workDir: File?,
	): ProcessBuilder =
		ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
			workDir?.let { directory(it) }
			environment().putAll(spec.environment)
			redirectErrorStream(false)
			TermuxProcessEnvironment.applyTo(environment(), appFilesDir)
		}

	override fun isCommandRunning(executionId: String): Boolean = runningCommands[executionId]?.isRunning() == true

	// onComplete removes the entry: a GradleTask stays running until Gradle has stopped.
	override fun cancelCommand(executionId: String): Boolean =
		runningCommands[executionId]?.let {
			it.cancel()
			true
		} ?: false

	override fun getRunningCommandCount(): Int = runningCommands.size

	fun cancelAllCommands() {
		runningCommands.entries.removeAll { (_, execution) ->
			execution.cancel()
			true
		}
	}

	private fun requirePermission() {
		if (PluginPermission.SYSTEM_COMMANDS !in permissions) {
			throw SecurityException(
				"Plugin $pluginId does not have SYSTEM_COMMANDS permission",
			)
		}
	}

	private fun requireConcurrencyLimit() {
		if (runningCommands.size >= MAX_CONCURRENT_COMMANDS) {
			throw IllegalStateException(
				"Plugin $pluginId has reached the maximum of $MAX_CONCURRENT_COMMANDS concurrent commands",
			)
		}
	}

	companion object {
		private const val MAX_CONCURRENT_COMMANDS = 3
	}
}

internal interface RunningCommand : CommandExecution {
	/** Starts the command; [onComplete] runs once it ends or is cancelled. */
	fun start(onComplete: () -> Unit)

	fun isRunning(): Boolean
}

/**
 * A shell command. [timeoutMs] is enforced by killing the process and all its descendants
 * ([ProcessTree]): SIGTERM, then SIGKILL for whatever has not exited [KILL_GRACE_MS] later.
 * cancel() sends SIGKILL to the tree at once. A command that exits on its own after [timeoutMs] but
 * before it is signalled keeps its own result. Its descendants are still killed if it exited after the
 * timeout's snapshot of the tree; if it exited before, Linux has already reparented them out of reach.
 *
 * Once the process has ended, the output readers get [DRAIN_GRACE_MS] to reach end of stream. A
 * process that left the tree (a double-forked daemon, reparented to init) can still hold stdout or
 * stderr open; past that grace the command completes with the output read so far and the pipes are
 * closed. Lines read after that are dropped, though one already read can still follow ExitCode in
 * [output]. Android unblocks a read when its stream is closed; a desktop JVM does not, so there the
 * reader thread stays blocked until that process exits. Such a process is not killed.
 */
private class CommandExecutionImpl(
	override val executionId: String,
	private val processBuilder: ProcessBuilder,
	private val timeoutMs: Long,
	private val afterTimeoutSnapshot: (Process) -> Unit,
) : RunningCommand {
	private val outputChannel = Channel<CommandOutput>(capacity = Channel.UNLIMITED)
	private val resultDeferred = CompletableDeferred<CommandResult>()
	private val scope = CoroutineScope(Dispatchers.IO + Job())

	@Volatile
	private var process: Process? = null

	// Recorded before [process] is published, so every kill compares against the pid it started with.
	@Volatile
	private var root: ProcessTree.Proc? = null

	// Appended by the reader threads, read by whichever thread completes the result.
	private val stdoutBuilder = StringBuilder()
	private val stderrBuilder = StringBuilder()

	// Also run by cancel(): a cancel landing before the launched body starts skips its call.
	@Volatile
	private var onComplete: () -> Unit = {}

	override val output: Flow<CommandOutput> = outputChannel.receiveAsFlow()

	override fun start(onComplete: () -> Unit) {
		this.onComplete = onComplete
		scope.launch {
			val startTime = System.currentTimeMillis()

			runCatching {
				val proc = processBuilder.start()
				root = ProcessTree.rootOf(proc)
				process = proc

				// Siblings, not children: a reader stuck on a pipe held open by a grandchild must not
				// hold up the result.
				val readers =
					listOf(
						scope.launch { readStream(proc, isStdErr = false) },
						scope.launch { readStream(proc, isStdErr = true) },
					)

				// Process.waitFor() ignores coroutine cancellation; runInterruptible lets cancel() interrupt it.
				val exited = runInterruptible { proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
				val timedOut = !exited && (stopTimedOut(proc) || !awaitExit(proc))
				drain(proc, readers)

				val duration = System.currentTimeMillis() - startTime
				if (timedOut) {
					CommandResult.Failure(-1, stdout(), stderr(), "Command timed out after ${timeoutMs}ms", duration)
				} else {
					val exitCode = proc.exitValue()
					outputChannel.trySend(CommandOutput.ExitCode(exitCode))
					if (exitCode == 0) {
						CommandResult.Success(exitCode, stdout(), stderr(), duration)
					} else {
						CommandResult.Failure(exitCode, stdout(), stderr(), null, duration)
					}
				}
			}.onSuccess { result ->
				outputChannel.close()
				resultDeferred.complete(result)
			}.onFailure { e ->
				process?.let(::killTreeNow)
				outputChannel.close()
				val duration = System.currentTimeMillis() - startTime
				val failureResult =
					when (e) {
						is kotlinx.coroutines.CancellationException -> {
							CommandResult.Cancelled(stdout(), stderr())
						}

						else -> {
							CommandResult.Failure(-1, stdout(), stderr(), "Unexpected error: ${e.message}", duration)
						}
					}
				if (resultDeferred.isActive) {
					resultDeferred.complete(failureResult)
				}
			}

			onComplete()
		}
	}

	// On [reaper], so a cancel() during the grace period cannot stop the escalation to SIGKILL: by
	// then the root may be gone and its children reachable only through this kill's snapshot.
	// The snapshot comes first: a root that exits now takes the link to its children with it. False if
	// the root exited on its own before it was signalled; its result then stands (see ProcessTree.kill).
	private suspend fun stopTimedOut(proc: Process): Boolean {
		val root = root
		return reaper
			.async {
				val tree = ProcessTree.snapshot(root, proc)
				afterTimeoutSnapshot(proc)
				ProcessTree.kill(proc, root, tree, KILL_GRACE_MS)
			}.await()
	}

	// stopTimedOut() found the root exited, so the JVM is about to reap it. Bounded all the same: a
	// command that is still running past this is stopped and reported as timed out.
	private suspend fun awaitExit(proc: Process): Boolean {
		if (runInterruptible { proc.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }) return true
		log.warn("{} still runs after it was found to have exited; stopping it", proc)
		proc.destroyForcibly()
		return false
	}

	// Off the caller's thread (cancel() may run on main), and outside [scope], which cancel() cancels.
	// The result is already Cancelled, so later output is not wanted: closing the pipes frees a reader
	// blocked on one that a process outside the tree holds open.
	private fun killTreeNow(proc: Process) {
		val root = root
		reaper.launch {
			ProcessTree.kill(proc, root, ProcessTree.snapshot(root, proc), graceMs = 0)
			closeOutput(proc)
		}
	}

	private suspend fun drain(
		proc: Process,
		readers: List<Job>,
	) {
		if (withTimeoutOrNull(DRAIN_GRACE_MS) { readers.joinAll() } != null) return
		readers.forEach { it.cancel() }
		closeOutput(proc)
	}

	private fun closeOutput(proc: Process) {
		runCatching { proc.inputStream.close() }
		runCatching { proc.errorStream.close() }
	}

	private fun readStream(
		process: Process,
		isStdErr: Boolean,
	) {
		val stream = if (isStdErr) process.errorStream else process.inputStream
		val builder = if (isStdErr) stderrBuilder else stdoutBuilder
		try {
			BufferedReader(InputStreamReader(stream)).use { reader ->
				while (true) {
					val line = reader.readLine() ?: break
					synchronized(builder) {
						if (builder.length + line.length <= MAX_OUTPUT_BYTES) {
							builder.appendLine(line)
						}
					}
					val output = if (isStdErr) CommandOutput.StdErr(line) else CommandOutput.StdOut(line)
					// trySend: the channel is closed once the result is in, and a late line is dropped.
					outputChannel.trySend(output)
				}
			}
		} catch (_: IOException) {
			// drain() closed the stream, or the process was killed mid-read.
		}
	}

	private fun stdout() = synchronized(stdoutBuilder) { stdoutBuilder.toString() }

	private fun stderr() = synchronized(stderrBuilder) { stderrBuilder.toString() }

	override suspend fun await(): CommandResult = resultDeferred.await()

	override fun cancel() {
		process?.let(::killTreeNow)
		outputChannel.close()
		if (resultDeferred.isActive) {
			resultDeferred.complete(CommandResult.Cancelled(stdout(), stderr()))
		}
		scope.cancel()
		onComplete()
	}

	override fun isRunning(): Boolean = process?.isAlive == true

	companion object {
		private const val MAX_OUTPUT_BYTES = 10 * 1024 * 1024
		private const val KILL_GRACE_MS = 2_000L
		private const val DRAIN_GRACE_MS = 2_000L
		private const val EXIT_WAIT_MS = 2_000L
		private val log = LoggerFactory.getLogger(CommandExecutionImpl::class.java)
		private val logKillFailure = CoroutineExceptionHandler { _, e -> log.error("Killing a command's processes failed", e) }
		private val reaper = CoroutineScope(Dispatchers.IO + SupervisorJob() + logKillFailure)
	}
}

private class RejectedCommandExecution(
	override val executionId: String,
	error: String,
) : CommandExecution {
	private val result = CommandResult.Failure(-1, "", "", error, 0)

	override val output: Flow<CommandOutput> = emptyFlow()

	override suspend fun await(): CommandResult = result

	override fun cancel() = Unit
}
