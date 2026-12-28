package org.appdevforall.codeonthego.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.activities.editor.QuickBuildClobberConfirmation
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.models.ApkMetadata
import org.appdevforall.codeonthego.models.InstallTaskRequest
import org.appdevforall.codeonthego.models.installTaskRequestsIn
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.api.AndroidModule
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.isPluginProject
import org.appdevforall.codeonthego.projects.models.assembleTaskOutputListingFile
import org.appdevforall.codeonthego.projects.models.buildDir
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.GradleBuildParams
import org.appdevforall.codeonthego.tooling.api.messages.TaskExecutionMessage
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

class BuildViewModel(
	private val projectManager: () -> IProjectManager = { IProjectManager.getInstance() },
	private val buildInProgressMessage: () -> String = {
		BaseApplication.baseInstance.getString(R.string.build_in_progress_warning)
	},
) : ViewModel() {
	private val log = LoggerFactory.getLogger(BuildViewModel::class.java)

	private val _buildState = MutableStateFlow<BuildState>(BuildState.Idle)
	val buildState: StateFlow<BuildState> = _buildState

	/**
	 * The clobber confirmation this build's Run tap already settled (ADFA-4128), consumed once by
	 * the install. Held here rather than on the activity so a rotation mid-build does not lose it
	 * and re-ask; null means nobody asked, which makes the install fall back to asking.
	 */
	private var clobberAnswerAtTap: QuickBuildClobberConfirmation? = null

	/**
	 * Takes the tap's clobber answer, leaving nothing behind so a later build that never asked
	 * cannot inherit it.
	 */
	fun consumeClobberAnswerAtTap(): QuickBuildClobberConfirmation? = clobberAnswerAtTap.also { clobberAnswerAtTap = null }

	/**
	 * Builds the selected variant and hands the result to the installer.
	 *
	 * @param clobberAnswerAtTap what the Run tap's clobber check decided, so the install can tell
	 *   whether the answer has since changed and re-ask only then. Every build states its own,
	 *   defaulting to "nobody asked" - a build that inherited a previous tap's answer could skip a
	 *   confirmation that is genuinely owed.
	 * @param beforeBuild work that must finish BEFORE the build starts but AFTER the
	 *   in-progress reservation below - flushing unsaved editor buffers, so the build is of
	 *   what the user sees. It runs here rather than in the caller so three things hold: the
	 *   reserve-then-work race the guard below closes stays closed (caller-side, two taps can
	 *   both read Idle during a slow save on emulated storage), the build stays ordered against
	 *   anything else the caller issued, and the build runs in this ViewModel's scope rather
	 *   than one the caller's own teardown may already have cancelled.
	 *   Throwing aborts the build and lands in [BuildState.Error] - building stale on-disk
	 *   content is exactly what saving first is meant to prevent.
	 * @param onTerminalState invoked exactly once with the state the run ends on. [buildState] is
	 *   a conflated flow whose terminal values are transient — the editor resets `AwaitingInstall`
	 *   to `Idle` the moment it takes the APK — so a caller that must not miss the outcome (a
	 *   plugin waiting on a callback) has to be told directly rather than observe the flow.
	 */
	fun runQuickBuild(
		module: AndroidModule,
		variant: AndroidModels.AndroidVariant,
		launchInDebugMode: Boolean,
		launchProfilerAfterInstall: Boolean = false,
		gradleArgs: List<String> = emptyList(),
		clobberAnswerAtTap: QuickBuildClobberConfirmation? = null,
		beforeBuild: suspend () -> Unit = {},
		onTerminalState: ((BuildState) -> Unit)? = null,
	) {
		if (!claimBuildSlot(onTerminalState)) return
		this.clobberAnswerAtTap = clobberAnswerAtTap

		viewModelScope.launch {
			val reporter = RunReporter(onTerminalState)

			val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
			if (buildService == null) {
				reporter.finish(BuildState.Error("Build service not found."))
				return@launch
			}

			try {
				beforeBuild()

				val isPluginProject =
					withContext(Dispatchers.IO) {
						IProjectManager.getInstance().isPluginProject()
					}

				val taskName =
					if (isPluginProject) {
						if (variant.name.contains("debug", ignoreCase = true)) {
							":assemblePluginDebug"
						} else {
							":assemblePlugin"
						}
					} else {
						"${module.path}:${variant.mainArtifact.assembleTaskName}"
					}

				val message =
					TaskExecutionMessage(
						tasks = listOf(taskName),
						buildId = buildService.nextBuildId(BuildRunType.TaskRun),
						buildParams = GradleBuildParams(gradleArgs = gradleArgs),
					)

				val result =
					withContext(Dispatchers.IO) {
						buildService.executeTasks(message)
					}.await()

				if (result == null || !result.isSuccessful) {
					// A build the user stopped is not a failure, and it does not arrive as a
					// CancellationException -- the catch below only recognises the coroutine kind.
					// It comes back as a result carrying BUILD_CANCELLED, so without this the
					// user's own Stop finished as BuildState.Error("Task execution failed:
					// BUILD_CANCELLED"), with the enum name shown to them.
					if (result?.failure == TaskExecutionResult.Failure.BUILD_CANCELLED) {
						log.info("Build was cancelled by the user.")
						reporter.finish(BuildState.Idle)
						return@launch
					}
					// Another build claimed the slot after this action's isBuildInProgress check.
					if (result?.failure == TaskExecutionResult.Failure.BUILD_IN_PROGRESS) {
						throw RuntimeException(buildInProgressMessage())
					}
					throw RuntimeException("Task execution failed: ${result?.failure}")
				}

				if (isPluginProject) {
					val workspace = IProjectManager.getInstance().workspace
					val cgpFile = withContext(Dispatchers.IO) { findPluginCgpFile(workspace, variant.name) }
					if (cgpFile != null) {
						reporter.finish(BuildState.AwaitingPluginInstall(cgpFile))
					} else {
						log.warn("Plugin built successfully but no .cgp file under {}/plugin", workspace?.rootProject?.buildDir)
						reporter.finish(
							BuildState.Error("Plugin built but output file (.cgp) not found"),
						)
					}
					return@launch
				}

				val outputListingFile = variant.mainArtifact.assembleTaskOutputListingFile

				val apkFile =
					withContext(Dispatchers.IO) {
						ApkMetadata.findApkFile(outputListingFile)
					} ?: throw RuntimeException("No APK found in output listing file.")

				val apkExists = withContext(Dispatchers.IO) { apkFile.exists() }
				if (!apkExists) {
					throw RuntimeException("APK file specified does not exist: $apkFile")
				}

				reporter.finish(
					BuildState.AwaitingInstall(
						apkFile,
						launchInDebugMode,
						launchProfilerAfterInstall = launchProfilerAfterInstall,
					),
				)
			} catch (e: Exception) {
				if (e is CancellationException) {
					log.info("Build was cancelled by the user.")
					reporter.finish(BuildState.Idle)
				} else {
					log.error("Quick Run failed.", e)
					reporter.finish(BuildState.Error(e.message ?: "An unknown error occurred."))
				}
			}
		}
	}

	private inner class RunReporter(
		private val onTerminalState: ((BuildState) -> Unit)?,
	) {
		private var reported = false

		fun finish(state: BuildState) {
			_buildState.value = state
			if (!reported) {
				reported = true
				onTerminalState?.invoke(state)
			}
		}
	}

	private fun claimBuildSlot(onTerminalState: ((BuildState) -> Unit)?): Boolean {
		while (true) {
			val current = _buildState.value
			if (current is BuildState.InProgress) {
				log.warn("Build is already in progress. Ignoring new request.")
				onTerminalState?.invoke(BuildState.Error(buildInProgressMessage()))
				return false
			}
			if (_buildState.compareAndSet(current, BuildState.InProgress)) return true
		}
	}

	fun runTasks(
		tasks: List<String>,
		onTerminalState: ((BuildState) -> Unit)? = null,
	): Boolean {
		if (!claimBuildSlot(onTerminalState)) return false
		// Run Tasks never asked, so the install must ask: see clobberAnswerAtTap.
		clobberAnswerAtTap = null
		viewModelScope.launch {
			val reporter = RunReporter(onTerminalState)
			val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
			if (buildService == null) {
				reporter.finish(BuildState.Error("Build service not found."))
				return@launch
			}
			try {
				val result = withContext(Dispatchers.IO) { buildService.executeTasks(tasks) }.await()
				if (result == null || !result.isSuccessful) {
					if (result?.failure == TaskExecutionResult.Failure.BUILD_IN_PROGRESS) {
						throw RuntimeException(buildInProgressMessage())
					}
					throw RuntimeException("Task execution failed: ${result?.failure}")
				}
				val apkFile = withContext(Dispatchers.IO) { apkForInstallRequests(tasks) }
				if (apkFile == null) {
					reporter.finish(BuildState.Idle)
				} else {
					reporter.finish(BuildState.AwaitingInstall(apkFile, launchInDebugMode = false))
				}
			} catch (e: Exception) {
				if (e is CancellationException) {
					log.info("Build was cancelled by the user.")
					reporter.finish(BuildState.Idle)
				} else {
					log.error("Task run failed.", e)
					reporter.finish(BuildState.Error(e.message ?: "An unknown error occurred."))
				}
			}
		}
		return true
	}

	fun installsAnAppVariant(tasks: List<String>): Boolean = installTaskRequestsIn(tasks).any { appVariantFor(it) != null }

	private fun appVariantFor(request: InstallTaskRequest): AndroidModels.AndroidVariant? =
		projectManager()
			.getAndroidAppModules()
			.filter { request.modulePath == null || it.path == request.modulePath }
			.firstNotNullOfOrNull { module ->
				module.variantList.firstOrNull { it.mainArtifact.assembleTaskName == request.assembleTaskName }
			}

	private fun apkForInstallRequests(tasks: List<String>): File? {
		val resolved = installTaskRequestsIn(tasks).mapNotNull { request -> appVariantFor(request)?.let { request to it } }
		val (request, variant) = resolved.firstOrNull() ?: return null
		if (resolved.size > 1) {
			log.warn("Several install tasks were requested; only {} is installed.", request)
		}
		val apkFile =
			ApkMetadata.findApkFile(variant.mainArtifact.assembleTaskOutputListingFile)
				?: throw RuntimeException("No APK found in output listing file.")
		if (!apkFile.exists()) {
			throw RuntimeException("APK file specified does not exist: $apkFile")
		}
		return apkFile
	}

	/** Call this after the installation attempt to reset the state. */
	fun installationAttempted() {
		if (_buildState.value is BuildState.AwaitingInstall) {
			_buildState.value = BuildState.Idle
		}
	}

	/**
	 * Re-arms [BuildState.AwaitingInstall] when an install dispatch was dropped before anything
	 * user-visible happened (ADFA-4128): the flag-on install path parses the APK on IO after
	 * [installationAttempted] has already reset the state, so a configuration change mid-parse
	 * cancels the dispatch and would otherwise turn a successful build into no install and no
	 * message. This ViewModel outlives the activity, so the recreated activity's collector sees
	 * the re-armed state and retries. Only fires from [BuildState.Idle], so it cannot stomp a
	 * build the user started in the meantime.
	 */
	fun reArmInstall(state: BuildState.AwaitingInstall) {
		if (_buildState.value is BuildState.Idle) {
			_buildState.value = state
		}
	}

	/** Call this after the error has been shown once, so a lifecycle replay does not re-flash it. */
	fun errorDisplayed() {
		if (_buildState.value is BuildState.Error) {
			_buildState.value = BuildState.Idle
		}
	}

	/** Call this after the plugin installation attempt to reset the state. */
	fun pluginInstallationAttempted() {
		if (_buildState.value is BuildState.AwaitingPluginInstall) {
			_buildState.value = BuildState.Idle
		}
	}
}

/**
 * The newest `.cgp` a plugin build produced for [variantName], under the root project's build
 * directory as the synced model has it: relocated build output (ADFA-4930) is not under
 * `<project>/build`, which may still hold a plugin from before the relocation.
 *
 * @return null when there is no model or no matching `.cgp`.
 */
internal fun findPluginCgpFile(
	workspace: Workspace?,
	variantName: String,
): File? {
	val pluginDir = File(workspace?.rootProject?.buildDir ?: return null, "plugin")
	if (!pluginDir.exists()) return null

	val isDebug = variantName.contains("debug", ignoreCase = true)
	return pluginDir
		.listFiles { file -> file.extension.equals(PLUGIN_ARCHIVE_EXTENSION, ignoreCase = true) }
		?.filter { it.name.contains("-debug") == isDebug }
		?.maxByOrNull { it.lastModified() }
}
