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
package org.appdevforall.codeonthego.services.builder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.text.TextUtils
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import io.sentry.Sentry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.analytics.IAnalyticsManager
import org.appdevforall.codeonthego.analytics.gradle.BuildCompletedMetric
import org.appdevforall.codeonthego.analytics.gradle.BuildStartedMetric
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.eventbus.events.BuildCompletedEvent
import org.appdevforall.codeonthego.eventbus.events.BuildStartedEvent
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.managers.ToolsManager
import org.appdevforall.codeonthego.plugins.manager.services.IdeBuildServiceImpl
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.appdevforall.codeonthego.preferences.internal.DevOpsPreferences
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.quickbuild.ApkSigningCert
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.services.ToolingServerNotStartedException
import org.appdevforall.codeonthego.services.builder.ToolingServerRunner.OnServerStartListener
import org.appdevforall.codeonthego.tasks.ifCancelledOrInterrupted
import org.appdevforall.codeonthego.tasks.runOnUiThread
import org.appdevforall.codeonthego.tooling.api.ForwardingToolingApiClient
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_IDE_CERT
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_JDWP_ENABLED
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_LOG_SENDER_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_LOG_SENDER_ENABLED
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED
import org.appdevforall.codeonthego.tooling.api.IToolingApiClient
import org.appdevforall.codeonthego.tooling.api.IToolingApiServer
import org.appdevforall.codeonthego.tooling.api.messages.BuildId
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.ClientGradleBuildConfig
import org.appdevforall.codeonthego.tooling.api.messages.GradleBuildParams
import org.appdevforall.codeonthego.tooling.api.messages.InitializeProjectParams
import org.appdevforall.codeonthego.tooling.api.messages.LogMessageParams
import org.appdevforall.codeonthego.tooling.api.messages.TaskExecutionMessage
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildCancellationRequestResult
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildInfo
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildResult
import org.appdevforall.codeonthego.tooling.api.messages.result.GradleWrapperCheckResult
import org.appdevforall.codeonthego.tooling.api.messages.result.InitializeResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.BUILD_IN_PROGRESS
import org.appdevforall.codeonthego.tooling.api.models.ToolingServerMetadata
import org.appdevforall.codeonthego.tooling.events.ProgressEvent
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.Experiments
import org.appdevforall.codeonthego.utils.ResourceUtils
import org.appdevforall.codeonthego.utils.ZipUtils
import org.greenrobot.eventbus.EventBus
import org.koin.android.ext.android.inject
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Objects
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * A foreground service that handles interaction with the Gradle Tooling
 * API.
 *
 * @author Akash Yadav
 */
class GradleBuildService :
	Service(),
	BuildService,
	IToolingApiClient,
	ToolingServerRunner.Observer {
	private var mBinder: GradleServiceBinder? = null
	private var isToolingServerStarted = false

	// Atomic: two callers may race for the slot, and Quick Build's pre-check reads it cross-thread.
	private val buildSlot = MutableStateFlow(false)

	/**
	 * [isBuildInProgress] as a flow. A finished build's listener can run before the build frees the
	 * slot, so a caller waiting for the slot to free watches this instead of the listener.
	 */
	val buildSlotBusy: StateFlow<Boolean> = buildSlot.asStateFlow()

	override val isBuildInProgress: Boolean
		get() = buildSlot.value

	// Written only while the slot is held, by the build holding it.
	@Volatile
	override var currentBuildId: BuildId? = null
		private set

	/**
	 * Gradle output captured while the editor's listener is suppressed, oldest line first.
	 * Bounded by [MAX_INTERNAL_OUTPUT_LINES]; the routing/capture/drain logic lives in
	 * [InternalBuildOutputCapture] so it is JVM-testable without this service.
	 */
	private val internalBuildOutput = InternalBuildOutputCapture(MAX_INTERNAL_OUTPUT_LINES)

	/**
	 * Whether an INTERNAL build is running - a build the user never asked for that goes through the
	 * same [executeTasks] path as a Standard Run, today Quick Build's proxy app build.
	 *
	 * Held only through [withInternalBuild]; see [InternalBuildBracket] for why a leaked acquire
	 * strands the toolbar on the Cancel-build label.
	 */
	private val internalBuild =
		InternalBuildBracket(
			// Outermost internal build: drop any tail a previous one left unread, so a failure
			// report quotes this build and not the last one.
			onFirstAcquire = { internalBuildOutput.clear() },
			// postValue, not setValue: the bracket releases on the tooling API's thread.
			onHeldChanged = { held -> _internalBuildInProgress.postValue(held) },
		)

	private val _internalBuildInProgress = MutableLiveData(false)

	/**
	 * Whether an internal build is running, for surfaces that show "a build is running" without
	 * offering to cancel it - the user cannot cancel a build they never started.
	 */
	val internalBuildInProgress: LiveData<Boolean>
		get() = _internalBuildInProgress

	/** [internalBuildInProgress] read synchronously, for a surface syncing its own state. */
	val isInternalBuildInProgress: Boolean
		get() = internalBuild.isHeld

	/**
	 * The raw flag says the Gradle slot is busy; this one says the USER has a build running.
	 * Every UI decider reads this; every concurrency guard keeps reading the raw flag.
	 */
	override val isUserVisibleBuildInProgress: Boolean
		get() = isBuildInProgress && !internalBuild.isHeld

	/**
	 * Runs [block] as an INTERNAL build: the editor's build listener is suppressed for its duration
	 * and [progressListener] gets the output lines instead.
	 *
	 * Suppression exists to keep the proxy app's build out of the EDITOR's build UI - the modal
	 * first-build notice, the auto-opened output sheet, the Run button relabelled to "Cancel
	 * build" - not to make a 90-second build look like a hang. The listener gets the lines
	 * without any of that UI coming with them.
	 *
	 * There is no separate begin/end pair on purpose - a caller cannot separate the acquire from
	 * its release, so no early return, throw or cancellation can strand the editor's build UI with
	 * the Run button reading "Cancel build".
	 *
	 * @param progressListener called per output line on the tooling API's thread, so it must be
	 *   cheap and non-blocking; a throwing listener is logged and dropped, and the previous
	 *   listener is restored however [block] returns.
	 * @return whatever [block] returns.
	 */
	suspend fun <T> withInternalBuild(
		progressListener: ((String) -> Unit)? = null,
		block: suspend () -> T,
	): T = internalBuild.hold(progressListener, block)

	/**
	 * The editor's build listener, or null while an internal build is running. Every dispatch
	 * to [eventListener] goes through here: keying off the BUILD would need per-build
	 * identity, which [logOutput] and [onProgressEvent] simply do not carry.
	 *
	 * Only the LISTENER is suppressed. Analytics, the EventBus build events and the indexing
	 * hand-off still fire for internal builds - they are not user-visible surfaces, and
	 * consumers (e.g. the Kotlin language server) want them.
	 */
	private fun editorListener(): EventListener? = internalBuild.suppressWhileHeld(eventListener)

	/**
	 * We do not provide direct access to GradleBuildService instance to the
	 * Tooling API launcher as it may cause memory leaks. Instead, we create
	 * another client object which forwards all calls to us. So, when the
	 * service is destroyed, we release the reference to the service from this
	 * client.
	 */
	private var toolingApiClient: ForwardingToolingApiClient? = null
	private var toolingServerRunner: ToolingServerRunner? = null

	/**
	 * The Gradle daemon's pid, or `null` when no daemon is known to be running.
	 *
	 * Remembered here and not merely forwarded, because the listener is an activity. A daemon is
	 * reported once, when a build spawns it, and then outlives that build; an activity recreated
	 * after that -- a rotation, a font-scale change -- gets a listener that hears about new daemons
	 * only, so its memory chart silently loses the largest of the three processes. It reads this
	 * instead. See [onGradleDaemonStarted].
	 *
	 * Volatile because the two ends are on different threads: the tooling API's client callbacks
	 * write it on the RPC reader thread, and [ProjectHandlerActivity] reads it on the main thread
	 * while binding. Without it a recreated activity can read a stale `null` and quietly leave the
	 * daemon off the chart -- the very failure this field exists to prevent.
	 */
	@Volatile
	var gradleDaemonPid: Int? = null
		private set

	/**
	 * The tooling server's pid, or `null` while no started server has one.
	 *
	 * Same reason as [gradleDaemonPid]: [startToolingServer] reports the pid to whoever asked for
	 * the start, so an activity that finds the server already up never hears it.
	 */
	val toolingServerPid: Int?
		get() = toolingServerRunner?.takeIf { it.isStarted }?.pid
	private var outputReaderJob: Job? = null
	private var notificationManager: NotificationManager? = null
	private var server: IToolingApiServer? = null

	/**
	 * The RPC future of the build holding the slot, failed by [onServerExited]: the RPC layer never
	 * completes a request whose server process died, and only that completion clears
	 * [isBuildInProgress]. Never nulled - completing a finished future is a no-op.
	 */
	@Volatile
	private var pendingBuild: CompletableFuture<*>? = null
	private var eventListener: EventListener? = null
	private val analyticsManager: IAnalyticsManager by inject()

	private val buildSessionId = UUID.randomUUID().toString()
	private val buildId = AtomicLong(0)

	@Volatile
	private var tuningConfig: GradleTuningConfig? = null

	private val relocatedBuilds = RelocatedBuilds()

	private val ownSigningCert: String? by lazy { ApkSigningCert.ownSha256(applicationContext) }

	private val buildServiceScope =
		CoroutineScope(
			Dispatchers.Default + CoroutineName("GradleBuildService"),
		)

	private val isGradleWrapperAvailable: Boolean
		get() {
			val projectManager = ProjectManagerImpl.getInstance()
			val projectDir = projectManager.projectDirPath
			if (TextUtils.isEmpty(projectDir)) {
				return false
			}

			val projectRoot = Objects.requireNonNull(projectManager.projectDir)
			if (!projectRoot.exists()) {
				return false
			}

			val gradlew = File(projectRoot, "gradlew")
			val gradleWrapperJar = File(projectRoot, "gradle/wrapper/gradle-wrapper.jar")
			val gradleWrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
			return gradlew.exists() && gradleWrapperJar.exists() && gradleWrapperProps.exists()
		}

	private fun getBuildType(tasks: List<String>): String =
		tasks.firstOrNull()?.let { task ->
			when {
				task.contains("assembleDebug") -> "debug"
				task.contains("assembleRelease") -> "release"
				task.contains("clean") -> "clean"
				task.contains("build") -> "build"
				else -> "custom"
			}
		} ?: "unknown"

	override fun nextBuildId(runType: BuildRunType): BuildId =
		BuildId(
			buildSessionId = buildSessionId,
			buildId = buildId.incrementAndGet(),
			runType = runType,
		)

	companion object {
		@VisibleForTesting
		internal fun wrap(listener: EventListener?): EventListener? =
			if (listener == null) {
				null
			} else {
				object : EventListener {
					override fun prepareBuild(buildInfo: BuildInfo) {
						runOnUiThread { listener.prepareBuild(buildInfo) }
					}

					override fun onBuildSuccessful(tasks: List<String?>) {
						runOnUiThread { listener.onBuildSuccessful(tasks) }
					}

					override fun onGradleDaemonStarted(pid: Int) {
						runOnUiThread { listener.onGradleDaemonStarted(pid) }
					}

					override fun onGradleDaemonExited(pid: Int) {
						runOnUiThread { listener.onGradleDaemonExited(pid) }
					}

					override fun onProgressEvent(event: ProgressEvent) {
						runOnUiThread { listener.onProgressEvent(event) }
					}

					override fun onBuildFailed(
						tasks: List<String?>,
						failure: TaskExecutionResult.Failure?,
					) {
						runOnUiThread { listener.onBuildFailed(tasks, failure) }
					}

					override fun onOutput(line: String?) {
						runOnUiThread { listener.onOutput(line) }
					}
				}
			}

		private val log = LoggerFactory.getLogger(GradleBuildService::class.java)
		private val NOTIFICATION_ID = R.string.app_name
		private val SERVER_System_err = LoggerFactory.getLogger("ToolingApiErrorStream")

		/**
		 * How much of a suppressed internal build's output to keep for a failure report. Gradle
		 * puts the cause at the END of the stream, so a tail is the right shape; deep enough to
		 * hold the whole `FAILURE:` block after the configure chatter.
		 */
		private const val MAX_INTERNAL_OUTPUT_LINES = 200

		private const val ERROR_GRADLE_ENTERPRISE_PLUGIN = "gradle-enterprise-gradle-plugin"
		private const val ERROR_COULD_NOT_FIND_GRADLE = "Could not find com.gradle"

		private const val MESSAGE_SCAN_REQUIRES_PLUGIN =
			"The --scan option requires the Gradle Enterprise plugin."
		private const val MESSAGE_OPTION_DISABLED = "This option has been disabled."
		private const val MESSAGE_EXCEPTION_SCAN_DISABLED =
			"Disabled --scan option due to missing Gradle Enterprise plugin"
	}

	override fun onCreate() {
		notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
		showNotification(getString(R.string.build_status_idle), false)
		Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, this)
	}

	override fun isToolingServerStarted(): Boolean = isToolingServerStarted && server != null

	private fun showNotification(
		message: String,
		@Suppress("SameParameterValue") isProgress: Boolean,
	) {
		log.info("Showing notification to user...")
		createNotificationChannels()
		startForeground(NOTIFICATION_ID, buildNotification(message, isProgress))
	}

	private fun createNotificationChannels() {
		val buildNotificationChannel =
			NotificationChannel(
				BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE,
				getString(R.string.title_gradle_service_notification_channel),
				NotificationManager.IMPORTANCE_LOW,
			)
		NotificationManagerCompat
			.from(this)
			.createNotificationChannel(buildNotificationChannel)
	}

	private fun buildNotification(
		message: String,
		isProgress: Boolean,
	): Notification {
		val ticker = getString(R.string.title_gradle_service_notification_ticker)
		val title = getString(R.string.title_gradle_service_notification)
		val launch = packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
		val intent = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT)
		val builder =
			Notification
				.Builder(this, BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE)
				.setSmallIcon(R.drawable.ic_cogo_notification)
				.setTicker(ticker)
				.setWhen(System.currentTimeMillis())
				.setContentTitle(title)
				.setContentText(message)
				.setContentIntent(intent)

		if (isProgress) {
			builder.setProgress(100, 0, true)
		}
		return builder.build()
	}

	override fun onStartCommand(
		intent: Intent,
		flags: Int,
		startId: Int,
	): Int {
		// No point in restarting the service if it really gets killed.
		return START_NOT_STICKY
	}

	override fun onDestroy() {
		buildServiceScope.cancel()
		mBinder?.release()
		mBinder = null

		log.info("Service is being destroyed. Dismissing the shown notification...")
		notificationManager!!.cancel(NOTIFICATION_ID)

		val lookup = Lookup.getDefault()
		lookup.unregister(BuildService.KEY_BUILD_SERVICE)

		server?.also { server ->
			try {
				log.info("Shutting down Tooling API server...")
				// send the shutdown request but do not wait for the server to respond
				// the service should not block the onDestroy call in order to avoid timeouts
				// the tooling server must release resources and exit automatically
				IDEApplication.instance.coroutineScope.launch(Dispatchers.IO) {
					// This might result in an `IOException: stream closed` if the tooling server
					// process exited before we had a chance to send the shutdown request. Since
					// the server exits before we have a chance to communicate with it, the
					// OutputStream we use to send the request is closed as well, resulting in the
					// IOException.
					runCatching { server.shutdown().await() }
						.onFailure { err ->
							val actualCause = err.cause ?: err
							val message = actualCause.message?.lowercase() ?: ""
							if (message.contains("stream closed") || message.contains("broken pipe")) {
								log.info("Tooling API server stream closed during shutdown (expected)")
							} else {
								log.error("Failed to shutdown Tooling API server", err)
								Sentry.captureException(err)
							}
						}
				}
			} catch (e: Throwable) {
				if (e !is TimeoutException) {
					log.error("Failed to shutdown Tooling API server", e)
				}
			}
		}

		log.debug("Cancelling tooling server runner...")
		toolingServerRunner?.release()
		toolingServerRunner = null

		toolingApiClient?.client = null
		toolingApiClient = null
		isToolingServerStarted = false
	}

	override fun onBind(intent: Intent): IBinder? {
		if (mBinder == null) {
			mBinder = GradleServiceBinder(this)
		}
		return mBinder
	}

	override fun onListenerStarted(
		server: IToolingApiServer,
		errorStream: InputStream,
	) {
		startServerOutputReader(errorStream)
			.invokeOnCompletion { err ->
				log.info("tooling API server reader stopped: ${err?.message ?: "OK"}", err)
				outputReaderJob = null
			}

		this.server = server
		this.isToolingServerStarted = true
	}

	override fun onServerExited(exitCode: Int) {
		log.warn("Tooling API process terminated with exit code: {}", exitCode)
		// The runner has cleared its own started flag; without clearing this one too,
		// isToolingServerStarted() stays true and every build goes to a proxy whose process is
		// gone. With both cleared, the next bind's startToolingServer starts a fresh runner.
		isToolingServerStarted = false
		server = null
		// Without this the build that held the slot when the JVM died holds it for the rest of the
		// session: its RPC future never completes, and Run is refused as "build in progress".
		pendingBuild?.completeExceptionally(ToolingServerNotStartedException())
		stopForeground(STOP_FOREGROUND_REMOVE)
	}

	override fun getClient(): IToolingApiClient {
		if (toolingApiClient == null) {
			toolingApiClient = ForwardingToolingApiClient(this)
		}
		return toolingApiClient!!
	}

	override fun logMessage(params: LogMessageParams) {
		val logger = LoggerFactory.getLogger(params.tag)
		when (params.level) {
			'D' -> logger.debug(params.message)
			'W' -> logger.warn(params.message)
			'E' -> logger.error(params.message)
			'I' -> logger.info(params.message)
			else -> logger.trace(params.message)
		}
	}

	override fun logOutput(line: String) {
		// When the editor's listener is suppressed (an internal build is running), a bounded
		// tail is kept anyway: if that build FAILS it is the only copy of Gradle's reason,
		// since the tooling API's own failure is a bare enum. See takeInternalBuildOutput.
		internalBuildOutput.onLine(line, editorListener(), internalBuild.progressListener)
		// A plugin's run reads its own lines here, not the pane, which holds whatever ran last.
		IdeBuildServiceImpl.getInstance().onBuildOutput(line)
	}

	/**
	 * Takes and clears the current internal build's captured Gradle output.
	 *
	 * Draining rather than reading, so one failure's report can never be quoted against the next
	 * build.
	 *
	 * @return the captured lines, oldest first; empty when nothing was captured.
	 */
	fun takeInternalBuildOutput(): List<String> = internalBuildOutput.drain()

	override fun prepareBuild(buildInfo: BuildInfo): CompletableFuture<ClientGradleBuildConfig> =
		CompletableFuture.supplyAsync {
			updateNotification(getString(R.string.build_status_in_progress), true)

			val projectPath = ProjectManagerImpl.getInstance().projectDirPath
			val buildType = getBuildType(buildInfo.tasks)
			val isDebugBuild = buildType == "debug"

			val currentTuningConfig = tuningConfig
			var newTuningConfig: GradleTuningConfig? = null

			val isSync = buildInfo.buildId.runType == BuildRunType.ProjectSync

			@Suppress("SimplifyBooleanWithConstants")
			val extraArgs =
				getGradleExtraArgs(
					enableJdwp = JdwpOptions.JDWP_ENABLED && isDebugBuild,
					isSync = isSync,
				)
			relocatedBuilds.prepared(buildInfo, extraArgs)

			var buildParams =
				if (Experiments.isOn(Experiment.GRADLE_AUTO_TUNE)) {
					runCatching {
						newTuningConfig =
							GradleBuildTuner.autoTune(
								device = DeviceInfo.buildDeviceProfile(applicationContext),
								build = BuildProfile(isDebugBuild),
								previousConfig = currentTuningConfig,
								analyticsManager = analyticsManager,
								buildId = buildInfo.buildId,
							)

						tuningConfig = newTuningConfig
						GradleBuildTuner
							.toGradleBuildParams(tuningConfig = newTuningConfig)
							.run {
								copy(gradleArgs = BuildOutputLocation.withoutWatchConflict(gradleArgs + extraArgs))
							}
					}.onFailure { err ->
						log.error("Failed to auto-tune Gradle build", err)
						Sentry.captureException(err)
					}.getOrDefault(null)
				} else {
					null
				}

			if (buildParams == null) {
				buildParams = GradleBuildParams(gradleArgs = extraArgs)
			}

			analyticsManager.trackBuildRun(
				metric =
					BuildStartedMetric(
						buildId = buildInfo.buildId,
						buildType = buildType,
						projectPath = projectPath,
						tuningConfig = newTuningConfig,
					),
			)

			EventBus
				.getDefault()
				.post(
					BuildStartedEvent(buildInfo),
				)

			editorListener()?.prepareBuild(buildInfo)

			return@supplyAsync ClientGradleBuildConfig(
				buildParams = buildParams,
			)
		}

	override fun onGradleDaemonStarted(pid: Int) {
		log.info("Gradle daemon started: pid {}", pid)
		gradleDaemonPid = pid
		eventListener?.onGradleDaemonStarted(pid)
	}

	override fun onGradleDaemonExited(pid: Int) {
		log.info("Gradle daemon exited: pid {}", pid)
		if (gradleDaemonPid == pid) {
			gradleDaemonPid = null
		}
		eventListener?.onGradleDaemonExited(pid)
	}

	override fun onBuildSuccessful(result: BuildResult) {
		updateNotification(getString(R.string.build_status_sucess), false)

		dispatchBuildResult(result, true)
		editorListener()?.onBuildSuccessful(result.tasks)
	}

	/**
	 * What the notification in the shade says about a build that did not succeed.
	 *
	 * Extracted so it can be asserted: [onBuildFailed] needs a live service before it reaches this
	 * point, which is the same reason [EditorBuildEventListener] separates its own two decisions.
	 * Without a test here, deleting the cancelled arm left every test green while a build the user
	 * stopped went back to saying "Build failed" in the shade.
	 */
	@VisibleForTesting
	internal fun notificationStatusFor(failure: TaskExecutionResult.Failure?): Int =
		if (failure == TaskExecutionResult.Failure.BUILD_CANCELLED) {
			R.string.info_build_cancelled
		} else {
			R.string.build_status_failed
		}

	override fun onBuildFailed(result: BuildResult) {
		// The notification too, not only what reaches the listener: a build the user stopped left
		// "Build failed" in the shade whatever the chart said (ADFA-5542).
		updateNotification(getString(notificationStatusFor(result.failure)), false)

		dispatchBuildResult(result, false)
		editorListener()?.onBuildFailed(result.tasks, result.failure)
	}

	private fun dispatchBuildResult(
		result: BuildResult,
		isSuccess: Boolean,
	) {
		val buildType = getBuildType(result.tasks)
		analyticsManager.trackBuildCompleted(
			metric =
				BuildCompletedMetric(
					buildId = result.buildId,
					isSuccess = isSuccess,
					buildType = buildType,
					buildResult = result,
					relocatedOutput = relocatedBuilds.completed(result.buildId),
				),
		)

		buildServiceScope.launch {
			ProjectManagerImpl
				.getInstance()
				.indexingServiceManager
				.onBuildCompleted()
		}

		EventBus
			.getDefault()
			.post(
				BuildCompletedEvent(
					result = result,
				),
			)
	}

	override fun onProgressEvent(event: ProgressEvent) {
		editorListener()?.onProgressEvent(event)
	}

	private fun getGradleExtraArgs(
		enableJdwp: Boolean = JdwpOptions.JDWP_ENABLED,
		enableLogSender: Boolean = DevOpsPreferences.logsenderEnabled,
		isSync: Boolean,
	): List<String> {
		val extraArgs = ArrayList<String>()
		extraArgs.add("--init-script")
		extraArgs.add(Environment.INIT_SCRIPT.absolutePath)

		// Override the AAPT2 binary: the one downloaded from Maven is not built for Android.
		extraArgs.add("-Pandroid.aapt2FromMavenOverride=${Environment.AAPT2.absolutePath}")
		extraArgs.add("-P${PROPERTY_JDWP_ENABLED}=$enableJdwp")
		extraArgs.add("-P${PROPERTY_LOG_SENDER_ENABLED}=$enableLogSender")
		extraArgs.add("-P${PROPERTY_LOG_SENDER_AAR}=${Environment.LOGSENDER_AAR.absolutePath}")
		// Debuggable builds from Run and Debug both carry the runtime; Debug also adds wrap.sh
		// (DebugAction.gradleArgs), so switching between them changes only that.
		val directDebug = enableJdwp && Experiments.isOn(Experiment.DIRECT_DEBUG)
		extraArgs.add("-P${PROPERTY_TARGET_RUNTIME_ENABLED}=$directDebug")
		extraArgs.add("-P${PROPERTY_TARGET_RUNTIME_AAR}=${Environment.TARGET_RUNTIME_AAR.absolutePath}")
		// Not tied to enableJdwp: that needs the task name assembleDebug, and a flavored Debug build
		// (assembleFreeDebug) gets its runtime from wrap.sh (gradle-plugin), which still needs the
		// certificate.
		if (Experiments.isOn(Experiment.DIRECT_DEBUG) && !isSync) {
			// Without it the runtime refuses every caller, CoGo included: it never trusts the
			// package name alone.
			ownSigningCert?.let { extraArgs.add("-P${PROPERTY_IDE_CERT}=$it") }
				?: log.error("Cannot read CoGo's signing certificate; the target runtime will refuse CoGo")
		}

		extraArgs.addAll(relocatedBuildOutputArgs(isSync))

		if (BuildPreferences.isStacktraceEnabled) {
			extraArgs.add("--stacktrace")
		}
		if (BuildPreferences.isInfoEnabled) {
			extraArgs.add("--info")
		}
		if (BuildPreferences.isDebugEnabled) {
			extraArgs.add("--debug")
		}
		if (BuildPreferences.isWarningModeAllEnabled) {
			extraArgs.add("--warning-mode")
			extraArgs.add("all")
		}
		if (BuildPreferences.isBuildCacheEnabled) {
			extraArgs.add("--build-cache")
		}
		if (BuildPreferences.isOfflineEnabled) {
			extraArgs.add("--offline")
		}
		if (BuildPreferences.isScanEnabled) {
			if (isGradleEnterprisePluginAvailable()) {
				extraArgs.add("--scan")
			} else {
				log.warn("Gradle Enterprise plugin is not available. The --scan option has been disabled for this build.")
			}
		}

		return extraArgs
	}

	/**
	 * The arguments that move the open project's build output to app-private storage (ADFA-4930),
	 * or none. Every sync relocates, keeping output in the project folder only when the tree cannot
	 * be written; the model it produces records the outcome. A build follows that
	 * model, so it writes where the model (APK listing file, classpath) looks, and never falls back
	 * to the project folder, which would leave the model pointing at older output. Runs on the
	 * [prepareBuild] worker, so disk I/O is fine.
	 */
	private fun relocatedBuildOutputArgs(isSync: Boolean): List<String> {
		val projectDir =
			ProjectManagerImpl
				.getInstance()
				.projectDirPath
				.takeIf { it.isNotBlank() }
				?.let(::File) ?: return emptyList()
		val tree = BuildOutputLocation.treeFor(noBackupFilesDir, projectDir)

		if (!isSync) {
			if (BuildOutputLocation.modelRelocated(noBackupFilesDir, projectDir) != true) return emptyList()
			if (!BuildOutputLocation.prepare(tree, projectDir)) {
				log.warn("Cannot write build output directory {}; Gradle will report it", tree)
			}
			return BuildOutputLocation.gradleArgs(tree)
		}

		val args = BuildOutputLocation.syncArgs(tree, projectDir)
		if (args.isEmpty()) log.warn("Cannot write build output directory {}; syncing with output in the project folder", tree)
		return args
	}

	override fun checkGradleWrapperAvailability(): CompletableFuture<GradleWrapperCheckResult> =
		if (isGradleWrapperAvailable) {
			CompletableFuture.completedFuture(
				GradleWrapperCheckResult(true),
			)
		} else {
			installWrapper()
		}

	/**
	 * Redirects start notifications to [listener], or drops them when it is null. A no-op until the
	 * tooling server runner exists.
	 *
	 * @param listener notified once the tooling server is up.
	 */
	internal fun setServerListener(listener: OnServerStartListener?) {
		if (toolingServerRunner != null) {
			toolingServerRunner!!.setListener(listener)
		}
	}

	private fun installWrapper(): CompletableFuture<GradleWrapperCheckResult> {
		eventListener?.also { eventListener ->
			eventListener.onOutput("-------------------- NOTE --------------------")
			eventListener.onOutput(getString(R.string.msg_installing_gradlew))
			eventListener.onOutput("----------------------------------------------")
		}
		return CompletableFuture.supplyAsync { doInstallWrapper() }
	}

	private fun doInstallWrapper(): GradleWrapperCheckResult {
		val extracted = File(Environment.TMP_DIR, "gradle-wrapper.zip")
		if (!ResourceUtils.copyFileFromAssets(
				ToolsManager.getCommonAsset("gradle-wrapper.zip"),
				extracted.absolutePath,
			)
		) {
			log.error("Unable to extract gradle-plugin.zip from IDE resources.")
			return GradleWrapperCheckResult(false)
		}
		try {
			val projectDir = ProjectManagerImpl.getInstance().projectDir
			val result = ZipUtils.unzipFile(extracted, projectDir)
			if (result.skipped.isNotEmpty()) {
				log.warn("Gradle wrapper entries not extracted (existing symlinks left alone): {}", result.skipped)
			}

			// Success means the wrapper is actually usable, not merely that unzipFile returned: an
			// entry skipped over a user's own symlink is fine as long as the files it needs exist.
			val missing =
				listOf("gradlew", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties")
					.filter { !File(projectDir, it).exists() }
			if (missing.isEmpty()) {
				return GradleWrapperCheckResult(true)
			}
			log.error("Gradle wrapper installation is incomplete; missing: {}", missing)
		} catch (e: IOException) {
			log.error("An error occurred while extracting Gradle wrapper", e)
		}
		return GradleWrapperCheckResult(false)
	}

	private fun updateNotification(
		message: String,
		isProgress: Boolean,
	) {
		runOnUiThread { doUpdateNotification(message, isProgress) }
	}

	private fun doUpdateNotification(
		message: String,
		isProgress: Boolean,
	) {
		(getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(
			NOTIFICATION_ID,
			buildNotification(message, isProgress),
		)
	}

	override fun metadata(): CompletableFuture<ToolingServerMetadata> {
		checkServerStarted()
		return server!!.metadata()
	}

	override fun initializeProject(params: InitializeProjectParams): CompletableFuture<InitializeResult> {
		checkServerStarted()
		Objects.requireNonNull(params)
		return try {
			performBuildTasks(refused = InitializeResult.Failure(BUILD_IN_PROGRESS)) { server!!.initialize(params) }
		} catch (_: ScanPluginMissingException) {
			log.info("Retrying initialization without --scan option...")
			initializeProject(params)
		}
	}

	override fun executeTasks(tasks: List<String>): CompletableFuture<TaskExecutionResult> =
		executeTasks(
			message =
				TaskExecutionMessage(
					tasks = tasks,
					buildId = nextBuildId(BuildRunType.TaskRun),
				),
		)

	override fun executeTasks(message: TaskExecutionMessage): CompletableFuture<TaskExecutionResult> {
		checkServerStarted()

		val future =
			performBuildTasks(refused = TaskExecutionResult(false, BUILD_IN_PROGRESS)) {
				currentBuildId = message.buildId
				server!!.executeTasks(message)
			}

		return future.handle { result, exception ->
			if (exception != null) {
				val cause = exception.cause
				if (cause is ScanPluginMissingException) {
					log.info("Retrying build without --scan option...")
					return@handle executeTasks(message).get()
				}
				throw CompletionException(exception)
			}
			return@handle result
		}
	}

	override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> {
		checkServerStarted()
		return server!!.cancelCurrentBuild()
	}

	private fun <T> performBuildTasks(
		refused: T,
		dispatch: () -> CompletableFuture<T>,
	): CompletableFuture<T> {
		// Claimed before the request is sent and released only by the build that claimed it, so a
		// refused request can neither reach the tooling server nor free another build's slot.
		if (!buildSlot.compareAndSet(false, true)) {
			logBuildInProgress()
			// Not null: markBuildAsFinished turns a failed build into null, and callers must tell a
			// build that never started from one that failed.
			return CompletableFuture.completedFuture(refused)
		}
		val future =
			try {
				dispatch()
			} catch (e: Throwable) {
				currentBuildId = null
				buildSlot.value = false
				throw e
			}
		pendingBuild = future

		return CompletableFuture
			.runAsync { ensureTmpdir() }
			.handleAsync { _, _ ->
				try {
					return@handleAsync future.get()
				} catch (e: Throwable) {
					if (BuildPreferences.isScanEnabled &&
						(
							e.toString().contains(ERROR_GRADLE_ENTERPRISE_PLUGIN) ||
								e.toString().contains(ERROR_COULD_NOT_FIND_GRADLE)
						)
					) {
						BuildPreferences.isScanEnabled = false

						editorListener()?.onOutput(MESSAGE_SCAN_REQUIRES_PLUGIN)
						editorListener()?.onOutput(MESSAGE_OPTION_DISABLED)

						throw ScanPluginMissingException(MESSAGE_EXCEPTION_SCAN_DISABLED)
					}

					throw CompletionException(e)
				}
			}.handle(this::markBuildAsFinished)
	}

	/**
	 * Signals that `--scan` was requested without the Gradle Enterprise plugin, so the build should
	 * be retried without it.
	 *
	 * @param message what to report about the disabled option.
	 */
	class ScanPluginMissingException(
		message: String,
	) : Exception(message)

	private fun isGradleEnterprisePluginAvailable(): Boolean {
		val projectDir = ProjectManagerImpl.getInstance().projectDir

		val settingsFiles =
			listOf(
				File(projectDir, "settings.gradle"),
				File(projectDir, "settings.gradle.kts"),
			)

		for (file in settingsFiles) {
			if (file.exists()) {
				try {
					val content = file.readText()
					if (content.contains("com.gradle.enterprise")) {
						return true
					}
				} catch (e: Exception) {
					log.error("Error reading settings file: ${file.name}", e)
				}
			}
		}

		return false
	}

	@Throws(ToolingServerNotStartedException::class)
	private fun checkServerStarted() {
		if (!isToolingServerStarted()) {
			throw ToolingServerNotStartedException()
		}
	}

	private fun ensureTmpdir() {
		Environment.mkdirIfNotExists(Environment.TMP_DIR)
	}

	private fun logBuildInProgress() {
		log.warn("A build is already in progress!")
	}

	@Suppress("UNUSED_PARAMETER")
	private fun <T> markBuildAsFinished(
		result: T,
		throwable: Throwable?,
	): T {
		currentBuildId = null
		buildSlot.value = false
		return result
	}

	/**
	 * Starts the tooling server if it is not up yet; otherwise tells [listener] about the running
	 * one straight away.
	 *
	 * @param listener notified once the server is available.
	 */
	internal fun startToolingServer(listener: OnServerStartListener?) {
		if (toolingServerRunner?.isStarted != true) {
			val envs = TermuxShellEnvironment().getEnvironment(this, false)
			toolingServerRunner = ToolingServerRunner(listener, this, this).also { it.startAsync(envs) }
			return
		}

		if (toolingServerRunner!!.isStarted && listener != null) {
			listener.onServerStarted(toolingServerRunner!!.pid!!)
		} else {
			setServerListener(listener)
		}
	}

	/**
	 * Installs the editor's build listener, wrapped so every callback arrives on the UI thread.
	 *
	 * @param eventListener the listener to install, or null to remove the current one.
	 * @return this service, for chaining.
	 */
	fun setEventListener(eventListener: EventListener?): GradleBuildService {
		if (eventListener == null) {
			this.eventListener = null
			return this
		}
		this.eventListener = wrap(eventListener)
		return this
	}

	private fun startServerOutputReader(input: InputStream): Job {
		outputReaderJob?.let { job ->
			if (job.isActive) {
				return job
			}
		}

		return buildServiceScope
			.launch(
				Dispatchers.IO + CoroutineName("ToolingServerErrorReader"),
			) {
				val reader = input.bufferedReader()
				try {
					reader.forEachLine { line ->
						SERVER_System_err.debug(line)
						if (!isActive) throw CancellationException()
					}
				} catch (e: Throwable) {
					e.ifCancelledOrInterrupted(suppress = true) {
						return@launch
					}

					// A dead reader only costs us the server's stderr log, so fail silently.
					log.error("Failed to read tooling server output", e)
				}
			}.also { job ->
				outputReaderJob = job
			}
	}

	/** Handles events received from a Gradle build. */
	interface EventListener {
		/**
		 * Called just before a build is started.
		 *
		 * @param buildInfo The information about the build to be executed.
		 * @see IToolingApiClient.prepareBuild
		 */
		fun prepareBuild(buildInfo: BuildInfo)

		/**
		 * Called when a build is successful.
		 *
		 * @param tasks The tasks that were run.
		 * @see IToolingApiClient.onBuildSuccessful
		 */
		fun onBuildSuccessful(tasks: List<String?>)

		/**
		 * Called when the Gradle daemon has been identified by the tooling server.
		 *
		 * Deliberately not defaulted. An interface default here let the wrapper satisfy the
		 * interface without forwarding, so the daemon callbacks were silently swallowed;
		 * GradleBuildServiceListenerWrapperTest asserts no callback on this interface has one.
		 *
		 * @param pid The process id of the Gradle daemon.
		 * @see IToolingApiClient.onGradleDaemonStarted
		 */
		fun onGradleDaemonStarted(pid: Int)

		/**
		 * Called when the Gradle daemon has exited.
		 *
		 * @param pid The process id of the daemon that exited.
		 * @see IToolingApiClient.onGradleDaemonExited
		 */
		fun onGradleDaemonExited(pid: Int)

		/**
		 * Called when a progress event is received from the Tooling API server.
		 *
		 * @param event The event model describing the event.
		 */
		fun onProgressEvent(event: ProgressEvent)

		/**
		 * Called when a build fails.
		 *
		 * A build the user cancelled arrives here too, and [failure] is what tells the two apart.
		 * It comes from the server, which classifies the throwable Gradle raised -- the only place
		 * the answer is known rather than inferred (ADFA-5542).
		 *
		 * @param tasks The tasks that were run.
		 * @param failure Why the build failed. Never null from this server, which classifies every
		 *    failure before reporting it; nullable because the wire type allows a server that does
		 *    not. A null is treated as an ordinary failure, which is the safe reading -- reporting
		 *    a real failure as a cancel would hide it.
		 * @see IToolingApiClient.onBuildFailed
		 */
		fun onBuildFailed(
			tasks: List<String?>,
			failure: TaskExecutionResult.Failure?,
		)

		/**
		 * Called when the output line is received.
		 *
		 * @param line The line of the build output.
		 */
		fun onOutput(line: String?)
	}
}
