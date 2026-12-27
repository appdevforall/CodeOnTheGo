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

package org.appdevforall.codeonthego.tooling.impl

import org.appdevforall.codeonthego.tooling.api.IToolingApiClient
import org.appdevforall.codeonthego.tooling.api.IToolingApiServer
import org.appdevforall.codeonthego.tooling.api.messages.BuildId
import org.appdevforall.codeonthego.tooling.api.messages.ClientGradleBuildConfig
import org.appdevforall.codeonthego.tooling.api.messages.GradleDistributionParams
import org.appdevforall.codeonthego.tooling.api.messages.GradleDistributionType
import org.appdevforall.codeonthego.tooling.api.messages.InitializeProjectParams
import org.appdevforall.codeonthego.tooling.api.messages.TaskExecutionMessage
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildCancellationRequestResult
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildCancellationRequestResult.Reason.CANCELLATION_ERROR
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildInfo
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildResult
import org.appdevforall.codeonthego.tooling.api.messages.result.InitializeResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.BUILD_CANCELLED
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.BUILD_FAILED
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.CONNECTION_CLOSED
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.CONNECTION_ERROR
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_DIRECTORY_INACCESSIBLE
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_DIRECTORY
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_FOUND
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_INITIALIZED
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.UNKNOWN
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.UNSUPPORTED_BUILD_ARGUMENT
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.UNSUPPORTED_CONFIGURATION
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.UNSUPPORTED_GRADLE_VERSION
import org.appdevforall.codeonthego.tooling.api.models.ToolingServerMetadata
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper
import org.appdevforall.codeonthego.tooling.impl.sync.RootModelBuilder
import org.appdevforall.codeonthego.tooling.impl.sync.RootProjectModelBuilderParams
import org.appdevforall.codeonthego.tooling.impl.util.configureFrom
import org.appdevforall.codeonthego.utils.StopWatch
import org.appdevforall.codeonthego.utils.withStopWatch
import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.BuildException
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.UnsupportedVersionException
import org.gradle.tooling.exceptions.UnsupportedBuildArgumentException
import org.gradle.tooling.exceptions.UnsupportedOperationConfigurationException
import org.gradle.tooling.internal.consumer.DefaultGradleConnector
import org.jetbrains.annotations.VisibleForTesting
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Implementation for the Gradle Tooling API server.
 *
 * @author Akash Yadav
 */
internal class ToolingApiServerImpl(
	private val newDaemonWatcher: (onStarted: (Int) -> Unit, onExited: (Int) -> Unit) -> GradleDaemonWatcher =
		{ onStarted, onExited -> GradleDaemonWatcher(onStarted = onStarted, onExited = onExited) },
) : IToolingApiServer {
	private var client: IToolingApiClient? = null
	private var connector: GradleConnector? = null
	private var connection: ProjectConnection? = null
	private var lastInitParams: InitializeProjectParams? = null

	@Suppress("ktlint:standard:backing-property-naming")
	private var _buildCancellationToken: CancellationTokenSource? = null

	private val cancellationTokenAccessLock = ReentrantLock(true)
	private var buildCancellationToken: CancellationTokenSource?
		get() = cancellationTokenAccessLock.withLock { _buildCancellationToken }
		set(value) = cancellationTokenAccessLock.withLock { _buildCancellationToken = value }

	/** Whether the project has been initialized or not. */
	var isInitialized: Boolean = false
		private set

	/** Whether a build or project synchronization is in progress. */
	private var isBuildInProgress: Boolean = false

	/** Whether the server has a live connection to Gradle. */
	val isConnected: Boolean
		get() = connector != null || connection != null

	companion object {
		private val log = LoggerFactory.getLogger(ToolingApiServerImpl::class.java)
	}

	@VisibleForTesting
	internal fun getOrConnectProject(
		projectDir: File,
		forceConnect: Boolean = false,
		initParams: InitializeProjectParams? = null,
		gradleDist: GradleDistributionParams =
			initParams?.gradleDistribution
				?: GradleDistributionParams.WRAPPER,
	): Pair<GradleConnector, ProjectConnection> =
		withStopWatch("getOrConnectProject") {
			if (!forceConnect && connector != null && connection != null) {
				return@withStopWatch connector!! to connection!!
			}

			if (forceConnect) {
				connector?.disconnect()
			}

			val connector = GradleConnector.newConnector().forProjectDirectory(projectDir)
			setupConnectorForGradleInstallation(connector, gradleDist)

			val connection = connector.connect()

			this.connector = connector
			this.connection = connection

			connector to connection
		}

	override fun metadata(): CompletableFuture<ToolingServerMetadata> =
		CompletableFuture.supplyAsync {
			ToolingServerMetadata(ProcessHandle.current().pid().toInt())
		}

	override fun initialize(params: InitializeProjectParams): CompletableFuture<InitializeResult> {
		return runBuild {
			val start = System.currentTimeMillis()
			try {
				return@runBuild doInitialize(params, start)
			} catch (err: Throwable) {
				log.error("Failed to initialize project", err)
				return@runBuild InitializeResult.Failure(
					notifyBuildFailure(params.buildId, emptyList(), start, err),
				)
			}
		}
	}

	@VisibleForTesting
	internal fun doInitialize(
		params: InitializeProjectParams,
		start: Long,
	): InitializeResult {
		log.debug("Received project initialization request with params: {}", params)

		if (params.gradleDistribution.type == GradleDistributionType.GRADLE_WRAPPER) {
			Main.checkGradleWrapper()
		}

		if (buildCancellationToken != null) {
			cancelCurrentBuild().get()
		}

		val projectDir = File(params.directory)
		val failureReason = validateProjectDirectory(projectDir)

		if (failureReason != null) {
			log.error("Cannot initialize project: {}", failureReason)
			return InitializeResult.Failure(failureReason)
		}

		val stopWatch = StopWatch("Connection to project")
		val isReinitializing =
			connector != null && connection != null && params == lastInitParams

		if (isReinitializing) {
			log.info("Project is being reinitialized")
			log.info("Reusing connector instance...")
		}

		val (_, connection) =
			getOrConnectProject(
				projectDir = projectDir,
				forceConnect = !isReinitializing,
				initParams = params,
			)

		lastInitParams = params

		// we're now ready to run Gradle tasks
		isInitialized = true

		val cacheFile = ProjectSyncHelper.cacheFileForProject(projectDir)
		val syncMetaFile = ProjectSyncHelper.syncMetaFileForProject(projectDir)

		if (params.needsGradleSync ||
			!ProjectSyncHelper.areSyncFilesReadable(projectDir) ||
			!ProjectSyncHelper.isSyncMetaVersionCurrent(syncMetaFile)
		) {
			val cancellationToken = GradleConnector.newCancellationTokenSource()
			buildCancellationToken = cancellationToken

			val buildInfo = BuildInfo(params.buildId, emptyList())
			val clientConfig = doPrepareBuild(buildInfo)

			val modelBuilderParams =
				RootProjectModelBuilderParams(
					projectConnection = connection,
					cancellationToken = cancellationToken.token(),
					projectCacheFile = cacheFile,
					projectSyncMetaFile = syncMetaFile,
					clientConfig = clientConfig,
				)

			try {
				RootModelBuilder.build(params, modelBuilderParams)
			} finally {
				// The sync path never cleared this on any outcome -- only shutdown() and an actual
				// Stop did. So after every sync a token for a finished build sat here: the next
				// Stop cancelled that dead source and answered wasEnqueued = true with no build
				// running, and the check at the top of this method cancelled it again on the next
				// initialize. The sibling of the same omission in executeTasks.
				buildCancellationToken = null
			}

			notifyBuildSuccess(
				BuildResult(
					tasks = emptyList(),
					buildId = params.buildId,
					durationMs = System.currentTimeMillis() - start,
				),
			)
		}

		stopWatch.log()
		return InitializeResult.Success(cacheFile)
	}

	private fun doPrepareBuild(buildInfo: BuildInfo): ClientGradleBuildConfig? {
		val clientConfig =
			runCatching {
				client?.prepareBuild(buildInfo)?.get(30, TimeUnit.SECONDS)
			}.onFailure { err ->
				log.error("An error occurred while preparing build", err)
				if (err is InterruptedException) {
					Thread.currentThread().interrupt()
				}
			}.getOrDefault(null)

		log.debug("got client config: {} (client={})", clientConfig, client)

		return clientConfig
	}

	@VisibleForTesting
	internal fun validateProjectDirectory(projectDirectory: File) =
		when {
			!projectDirectory.exists() -> PROJECT_NOT_FOUND
			!projectDirectory.isDirectory -> PROJECT_NOT_DIRECTORY
			!projectDirectory.canRead() -> PROJECT_DIRECTORY_INACCESSIBLE
			else -> null
		}

	override fun isServerInitialized(): CompletableFuture<Boolean> = CompletableFuture.supplyAsync { isInitialized }

	override fun executeTasks(message: TaskExecutionMessage): CompletableFuture<TaskExecutionResult> {
		return runBuild {
			val start = System.currentTimeMillis()
			if (!isServerInitialized().get()) {
				log.error("Cannot execute tasks: {}", PROJECT_NOT_INITIALIZED)
				return@runBuild TaskExecutionResult(false, PROJECT_NOT_INITIALIZED)
			}

			val lastInitParams = this.lastInitParams
			if (lastInitParams != null) {
				val projectDirectory = File(lastInitParams.directory)
				val failureReason = validateProjectDirectory(projectDirectory)
				if (failureReason != null) {
					log.error("Cannot execute tasks: {}", failureReason)
					return@runBuild TaskExecutionResult(isSuccessful = false, failureReason)
				}
			}

			log.debug("Received request to run tasks: {}", message)

			Main.checkGradleWrapper()

			val connection =
				checkNotNull(this.connection) {
					"ProjectConnection has not been initialized. Cannot execute tasks."
				}

			val builder = connection.newBuild()

			val buildInfo = BuildInfo(message.buildId, message.tasks)
			val clientConfig = doPrepareBuild(buildInfo)

			// System.in and System.out are used for communication between this server and the
			// client.
			val out = LoggingOutputStream()
			builder.setStandardInput("NoOp".byteInputStream())
			builder.setStandardError(out)
			builder.setStandardOutput(out)
			// Tasks go in the arguments, not forTasks, so a task option in buildParams binds to them.
			val progressListener = builder.configureFrom(clientConfig, message.buildParams, message.tasks)

			this.buildCancellationToken = GradleConnector.newCancellationTokenSource()
			builder.withCancellationToken(this.buildCancellationToken!!.token())

			try {
				try {
					builder.run()
				} finally {
					// The final transform count goes before the result (ADFA-7442).
					progressListener.flush()
				}
			} catch (error: Throwable) {
				log.error("Failed to run tasks: {}", message.tasks, error)
				return@runBuild TaskExecutionResult(
					false,
					notifyBuildFailure(message.buildId, message.tasks, start, error),
				)
			} finally {
				// On both paths. Only the success path cleared it, so every failed build left a
				// token behind for a source that was already finished. The next Stop then
				// cancelled that dead source and answered wasEnqueued = true while the live build
				// ran on, and [initialize] -- which cancels first whenever one is set -- paid for
				// a build that had ended long before.
				this.buildCancellationToken = null
			}

			notifyBuildSuccess(
				result =
					BuildResult(
						tasks = message.tasks,
						buildId = message.buildId,
						durationMs = System.currentTimeMillis() - start,
					),
			)
			return@runBuild TaskExecutionResult.SUCCESS
		}
	}

	private fun setupConnectorForGradleInstallation(
		connector: GradleConnector,
		params: GradleDistributionParams,
	) {
		when (params.type) {
			GradleDistributionType.GRADLE_WRAPPER -> {
				log.info("Using Gradle wrapper for build...")
			}

			GradleDistributionType.GRADLE_INSTALLATION -> {
				val file = File(params.value)
				if (!file.exists() || !file.isDirectory) {
					log.error("Specified Gradle installation does not exist: {}", params)
					return
				}

				log.info("Using Gradle installation: {}", file.canonicalPath)
				connector.useInstallation(file)
			}

			GradleDistributionType.GRADLE_VERSION -> {
				log.info("Using Gradle version '{}'", params.value)
				connector.useGradleVersion(params.value)
			}
		}
	}

	/**
	 * Finds the Gradle daemon and reports it to the client, so the memory chart can plot the process
	 * that actually holds the build's heap (ADFA-5514).
	 */
	private val lazyDaemonWatcher =
		lazy {
			newDaemonWatcher(
				{ pid -> client?.onGradleDaemonStarted(pid) },
				{ pid -> client?.onGradleDaemonExited(pid) },
			)
		}

	private val daemonWatcher by lazyDaemonWatcher

	/**
	 * Serialises constructing the watcher against stopping it.
	 *
	 * `shutdown` and `executeTasks` arrive as separate requests and run their bodies on the common
	 * pool, so a build submitted just before a shutdown can reach [startDaemonWatch] after shutdown
	 * has already asked whether a watcher exists. Without this, that build constructs a watcher, and
	 * its scheduler, that nothing will ever stop -- the leak this class's shutdown call exists to
	 * prevent, arriving by the one route the `isInitialized` check cannot see.
	 */
	private val daemonWatcherLock = Any()

	/** Guarded by [daemonWatcherLock]. */
	private var isDaemonWatcherShutdown = false

	/**
	 * Starts a daemon search for a build that is beginning, unless the server is shutting down.
	 *
	 * Only the construction is locked. `onBuildStarted` runs outside it, so a watcher stopped in
	 * between hits the rejection its own guard already handles rather than blocking a build thread.
	 */
	private fun startDaemonWatch() {
		val watcher =
			synchronized(daemonWatcherLock) {
				if (isDaemonWatcherShutdown) {
					return
				}
				daemonWatcher
			}
		watcher.onBuildStarted()
	}

	/**
	 * Tells the client a build failed, and answers with why.
	 *
	 * Both in one call on purpose. The classification and the notification used to be written
	 * separately at each failure site, which is how the notified [BuildResult] came to carry
	 * everything except the answer while the caller of the request got it (ADFA-5542). A site
	 * cannot now report a failure without saying which, or say one thing to the client and another
	 * to its caller.
	 */
	private fun notifyBuildFailure(
		buildId: BuildId,
		tasks: List<String>,
		startedAtMillis: Long,
		error: Throwable,
	): Failure {
		val failure = getTaskFailureType(error)
		client?.onBuildFailed(
			BuildResult(
				buildId = buildId,
				tasks = tasks,
				durationMs = System.currentTimeMillis() - startedAtMillis,
				failure = failure,
			),
		)
		return failure
	}

	private fun notifyBuildSuccess(result: BuildResult) {
		client?.onBuildSuccessful(result)
	}

	override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> {
		return CompletableFuture.supplyAsync {
			if (this.buildCancellationToken == null) {
				return@supplyAsync BuildCancellationRequestResult(
					wasEnqueued = false,
					failureReason = BuildCancellationRequestResult.Reason.NO_RUNNING_BUILD,
				)
			}

			try {
				this.buildCancellationToken!!.cancel()
				this.buildCancellationToken = null
			} catch (e: Exception) {
				val failureReason = CANCELLATION_ERROR
				failureReason.message = "${failureReason.message}: ${e.message}"
				return@supplyAsync BuildCancellationRequestResult(false, failureReason)
			}

			return@supplyAsync BuildCancellationRequestResult(true, null)
		}
	}

	override fun shutdown(): CompletableFuture<Void> =
		CompletableFuture.supplyAsync {
			log.info("Shutting down Tooling API Server...")

			// cancel running build, if any
			log.info("Cancelling running builds...")
			buildCancellationToken?.cancel()
			buildCancellationToken = null

			// Early, and deliberately not "late enough to report the daemon's exit".
			//
			// The leaked thread is the defect: unstopped, an in-flight poll chain goes on scanning
			// ProcessHandle.descendants() for up to a minute after the server is gone. Stopping it
			// here ends that at once, and means no later poll can report a daemon into an RPC
			// channel that is being torn down.
			//
			// Delivering the shutdown-time exit was tried and does not work. That report arrives
			// through handle.onExit().thenRun { scheduler.execute { ... } }, and onExit completes
			// on a process-reaper thread only once the OS has reaped the daemon -- strictly after
			// DefaultGradleConnector.close() returns. There is no point in this sequence where the
			// scheduler is still accepting work *and* the daemon has already been reaped, so the
			// report is not deliverable at shutdown whatever the ordering; keeping `client` alive
			// for it only widens the window in which a half-torn-down channel can be written to.
			// The client learns the daemon is gone when it reconnects, not from here.
			//
			// Through the lazy delegate rather than the property: touching the property would
			// construct a watcher, and its scheduler, only to shut it down again on a server that
			// never ran a build. The flag closes the other half of that: a build that reaches
			// startDaemonWatch after this point must not build one either. See daemonWatcherLock.
			val watcher =
				synchronized(daemonWatcherLock) {
					isDaemonWatcherShutdown = true
					if (lazyDaemonWatcher.isInitialized()) daemonWatcher else null
				}
			if (watcher != null) {
				log.info("Stopping the Gradle daemon watcher...")
				runCatching { watcher.shutdown() }
					.onFailure { log.warn("Could not stop the Gradle daemon watcher", it) }
			}

			val connection = this.connection
			val connector = this.connector
			this.connection = null
			this.connector = null

			// close connections asynchronously
			val connectionCloseFuture =
				CompletableFuture.runAsync {
					log.info("Closing connections...")
					connection?.close()
					connector?.disconnect()

					// Stop all daemons
					log.info("Stopping all Gradle Daemons...")
					DefaultGradleConnector.close()
				}

			// update the initialization flag before cancelling future
			this.isInitialized = false

			// cancelling this future will finish the Tooling API server process
			// see org.appdevforall.codeonthego.tooling.impl.Main.main(String[])
			log.info("Cancelling awaiting future...")
			Main.future?.cancel(true)

			this.client = null
			this.buildCancellationToken = null
			this.lastInitParams = null

			// wait for connections to close
			connectionCloseFuture.get()

			log.info("Shutdown request completed.")
			null
		}

	private fun getTaskFailureType(error: Throwable): Failure =
		when (error) {
			is BuildException -> BUILD_FAILED
			is BuildCancelledException -> BUILD_CANCELLED
			is UnsupportedOperationConfigurationException -> UNSUPPORTED_CONFIGURATION
			is UnsupportedVersionException -> UNSUPPORTED_GRADLE_VERSION
			is UnsupportedBuildArgumentException -> UNSUPPORTED_BUILD_ARGUMENT
			is GradleConnectionException -> CONNECTION_ERROR
			is java.lang.IllegalStateException -> CONNECTION_CLOSED
			else -> UNKNOWN
		}

	private inline fun <T : Any?> supplyAsync(crossinline action: () -> T): CompletableFuture<T> =
		CompletableFuture.supplyAsync {
			action()
		}

	private inline fun <T : Any?> runBuild(crossinline action: () -> T): CompletableFuture<T> =
		supplyAsync {
			if (isBuildInProgress) {
				log.error("Cannot run build, build is already in progress!")
				throw IllegalStateException("Build is already in progress")
			}

			isBuildInProgress = true
			startDaemonWatch()
			try {
				action()
			} finally {
				isBuildInProgress = false
			}
		}

	fun connect(client: IToolingApiClient) {
		this.client = client
	}
}
