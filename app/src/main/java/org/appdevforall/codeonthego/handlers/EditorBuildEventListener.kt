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

package org.appdevforall.codeonthego.handlers

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.annotation.VisibleForTesting
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.handlers.transform.ResourceTransformStatusStrings
import org.appdevforall.codeonthego.handlers.transform.TransformCountStore
import org.appdevforall.codeonthego.handlers.transform.TransformProgress
import org.appdevforall.codeonthego.handlers.transform.TransformRunKind
import org.appdevforall.codeonthego.handlers.transform.TransformStatusFormatter
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.builder.BuildResult
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.builder.LaunchResult
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.services.builder.GradleBuildService
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildInfo
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.events.ProgressEvent
import org.appdevforall.codeonthego.tooling.events.configuration.ProjectConfigurationStartEvent
import org.appdevforall.codeonthego.tooling.events.task.TaskFinishEvent
import org.appdevforall.codeonthego.tooling.events.task.TaskStartEvent
import org.appdevforall.codeonthego.tooling.events.transform.TransformCountEvent
import org.appdevforall.codeonthego.utils.MetricsAnnotationStore
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfo
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.utils.flashbarBuilder
import org.appdevforall.codeonthego.utils.infoIcon
import org.appdevforall.codeonthego.utils.showOnUiThread
import org.appdevforall.codeonthego.viewmodel.BuildOutputViewModel
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.ref.WeakReference
import org.appdevforall.codeonthego.plugins.manager.services.IdeBuildServiceImpl as IdeBuildService

/**
 * Handles events received from [GradleBuildService] updates [EditorHandlerActivity].
 * @author Akash Yadav
 */
class EditorBuildEventListener(
	/** Whether a build or sync holds the build slot; null when no build service is registered. */
	private val buildInProgress: () -> Boolean? = {
		Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)?.isBuildInProgress
	},
) : GradleBuildService.EventListener {
	private var lastStatusLine: String = ""

	/** Whether the status line now shows the transform progress, so the ticker should keep redrawing it. */
	private var transformLineShown = false

	/** The redraw blanked the line when the slot freed; an [onBuildFailed] still queued behind it owes the result. */
	private var transformLineBlanked = false
	private var transformFormatter: TransformStatusFormatter? = null

	/** Whether the cached strings, which hold the activity, are still kept. */
	@VisibleForTesting
	internal val holdsTransformStrings: Boolean
		get() = transformFormatter != null
	private val transformTicker = Handler(Looper.getMainLooper())
	private val transformTick =
		object : Runnable {
			override fun run() {
				val act = activityOrNull ?: return
				if (!transformLineShown) return
				// Nothing else would stop the redraw: a recreated activity gets a new listener, so this one hears no
				// more callbacks, and a tooling server that dies mid-build never sends its result.
				val slotFreed = buildInProgress() == false
				if (act.isDestroyed || slotFreed) {
					// With no result line coming, a count left on screen would read as a build still running.
					val blank = slotFreed && !act.isDestroyed && lastStatusLine.isEmpty()
					if (blank) act.setStatus("")
					stopTransformLine()
					transformLineBlanked = blank
					transformFormatter = null
					return
				}
				if (lastStatusLine.isEmpty()) act.setStatus(transformLineText(act))
				transformTicker.postDelayed(this, TRANSFORM_TICK_MS)
			}
		}

	/**
	 * Whether a count drawn in the last [TRANSFORM_HOLD_MS] still holds the status line. Task starts come every second or
	 * so during a build, and each used to replace the count at once, so the count flickered and most of its values were
	 * on screen too briefly to read (ADFA-7442, M2d).
	 */
	private var countHoldActive = false

	/** The latest task or configuration name that arrived during the hold; shown when the hold ends. */
	private var heldStatus: String? = null
	private val countHoldEnd =
		Runnable {
			countHoldActive = false
			val held = heldStatus ?: return@Runnable
			heldStatus = null
			val act = activityOrNull ?: return@Runnable
			// The hold can end before the next redraw sees the destroyed activity; its held name would then overwrite the
			// replacement activity's status through the shared EditorViewModel.
			if (act.isDestroyed) {
				stopTransformLine()
				transformFormatter = null
				return@Runnable
			}
			if (lastStatusLine.isNotEmpty() || !transformLineShown) return@Runnable
			transformLineShown = false
			act.setStatus(held)
		}

	private var buildStartTimeMs: Long = System.currentTimeMillis()
	private var lastOutputTimeMs: Long = SystemClock.elapsedRealtime()

	/**
	 * Whether the build now running drew a "Build started" marker.
	 *
	 * The outcome callbacks used to decide for themselves, from the task list they are handed --
	 * a different list from the one prepareBuild sees. If those two ever disagreed the chart got
	 * a start with no finish, or a finish with no start, which is the one thing a pair of markers
	 * exists to avoid. The build that started decides, and its outcome follows.
	 */
	@VisibleForTesting
	internal var annotatedBuild = false

	private var enabled = true
	private var activityReference: WeakReference<EditorHandlerActivity> = WeakReference(null)

	private val pluginBuildService by lazy {
		try {
			IdeBuildService.getInstance()
		} catch (e: Exception) {
			log.warn("Failed to get IdeBuildServiceImpl instance", e)
			null
		}
	}

	companion object {
		private val log = LoggerFactory.getLogger(EditorBuildEventListener::class.java)
		private const val TRANSFORM_TICK_MS = 1_000L
		private const val TRANSFORM_HOLD_MS = 2_000L
		private const val TRANSFORM_NOTICE_MS = 8_000L
	}

	private val activityOrNull: EditorHandlerActivity?
		get() = activityReference.get()
	private val activity: EditorHandlerActivity
		get() = checkNotNull(activityReference.get()) { "Activity reference has been destroyed!" }

	fun setActivity(activity: EditorHandlerActivity) {
		this.activityReference = WeakReference(activity)
		this.transformFormatter = null
		this.enabled = true
	}

	fun release() {
		stopTransformLine()
		activityReference.clear()
		this.transformFormatter = null
		this.enabled = false
	}

	override fun onGradleDaemonStarted(pid: Int) {
		checkActivity("onGradleDaemonStarted") ?: return
		activity.watchGradleDaemon(pid)
	}

	override fun onGradleDaemonExited(pid: Int) {
		checkActivity("onGradleDaemonExited") ?: return
		activity.unwatchGradleDaemon(pid)
	}

	override fun prepareBuild(buildInfo: BuildInfo) {
		// Before the activity check, not after: this listener outlives any one activity, so a
		// build whose outcome arrived with none attached would otherwise leave the flag set for
		// the next build to inherit and draw a finish for a build that never started.
		annotatedBuild = false
		stopTransformLine()
		transformFormatter = null

		val act = checkActivity("prepareBuild") ?: return

		// A project sync runs through the same callbacks with no tasks, so annotating every
		// prepareBuild put a "Build started" marker on the chart merely for opening a project --
		// and blamed the sync's own memory spike on a build the user never ran.
		//
		// The outcome callbacks are handed their own task list, which is not this one. Recorded
		// here so the pair is decided once, by the build that started.
		if (buildInfo.tasks.isNotEmpty()) {
			annotatedBuild = true
			act.recordBuildAnnotation(MetricsAnnotationStore.Kind.BUILD_STARTED)
		}

		pluginBuildService?.setBuildInProgress(true)

		val isFirstBuild = GeneralPreferences.isFirstBuild
		act
			.setStatus(
				act.getString(if (isFirstBuild) string.preparing_first else string.preparing),
			)

		if (isFirstBuild) {
			act.showFirstBuildNotice()
		}

		resetBuildTimers()
		val kind = transformRunKind(buildInfo)
		act.editorViewModel.startTransformRun(currentProjectDir(), kind, TransformCountStore.keyFor(kind, buildInfo.tasks))

		act.editorViewModel.isBuildInProgress = true
		act.content.bottomSheet.clearBuildOutput()

		if (buildInfo.tasks.isNotEmpty()) {
			onOutput(
				act.getString(R.string.title_run_tasks) + " : " + buildInfo.tasks,
			)
		}
	}

	/**
	 * Whether [failure] is the user's own Stop rather than something going wrong.
	 *
	 * One definition, because this callback used to ask the same question three times -- once in
	 * [failureMessage], once in [outcomeKind] and once inline -- which is how the chart and the
	 * messages beside it came to disagree in the first place.
	 */
	@VisibleForTesting
	internal fun isCancelled(failure: TaskExecutionResult.Failure?): Boolean = failure == TaskExecutionResult.Failure.BUILD_CANCELLED

	/**
	 * What a failed build is reported as, to the plugins and in the result the editor posts.
	 *
	 * [cancelledText] is passed in rather than resolved here so this can be asserted without an
	 * activity, for the same reason [outcomeKind] is separate: [onBuildFailed] returns early
	 * without one, so anything decided inside it is unreachable from a test.
	 */
	@VisibleForTesting
	internal fun failureMessage(
		failure: TaskExecutionResult.Failure?,
		cancelledText: String,
	): String =
		when {
			isCancelled(failure) -> cancelledText
			lastStatusLine.contains("BUILD FAILED") -> lastStatusLine
			else -> "Build failed. Check build output for details."
		}

	/**
	 * Which marker a failed build gets: the user's own cancel, or a real failure (ADFA-5542).
	 *
	 * [failure] is the server's own classification of the throwable Gradle raised. The listener
	 * used to answer this from a flag it set when the cancel was requested, which meant deciding
	 * from the order two main-thread runnables happened to run in -- and a cancel that overtook
	 * [prepareBuild] was cleared by it, so the build the user stopped was reported back to them as
	 * an error.
	 *
	 * Separated from [onBuildFailed] so the decision can be tested: that method needs a live
	 * activity before it reaches this point, and returns early without one.
	 */
	@VisibleForTesting
	internal fun outcomeKind(failure: TaskExecutionResult.Failure?): MetricsAnnotationStore.Kind =
		if (isCancelled(failure)) {
			MetricsAnnotationStore.Kind.BUILD_CANCELLED
		} else {
			MetricsAnnotationStore.Kind.BUILD_FAILED
		}

	private fun resetBuildTimers() {
		buildStartTimeMs = System.currentTimeMillis()
		lastOutputTimeMs = SystemClock.elapsedRealtime()
	}

	override fun onBuildSuccessful(tasks: List<String?>) {
		// Read before stopping: if the line still shows the transforms, Gradle printed no result line.
		val transformLineWasShown = transformLineShown || transformLineBlanked
		stopTransformLine()
		val act = checkActivity("onBuildSuccessful") ?: return

		if (annotatedBuild) {
			act.recordBuildAnnotation(MetricsAnnotationStore.Kind.BUILD_FINISHED)
		}
		annotatedBuild = false

		pluginBuildService?.notifyBuildFinished()

		analyzeCurrentFile()

		GeneralPreferences.isFirstBuild = false
		act.editorViewModel.isBuildInProgress = false
		act.editorViewModel.saveTransformCount(currentProjectDir())
		act.flashSuccess(R.string.build_status_sucess)
		if (transformLineWasShown) act.setStatus(act.getString(R.string.build_status_sucess))

		// Hand-back (ADFA-4128): any completed Gradle build may have rewritten build/
		// outputs beneath a live quick-build session; refresh its baseline.
		act.onExternalGradleBuildFinished()

		val message =
			if (lastStatusLine.contains("BUILD SUCCESSFUL")) lastStatusLine else "Build completed successfully."

		// Create a simulated LaunchResult because the build succeeded.
		// We assume the action that triggered this was a "build and run".
		val launchResult = LaunchResult(isSuccess = true, message = "Launch command issued.")

		// Pass the new launchResult to the BuildResult constructor
		act.notifyBuildResult(
			BuildResult(
				isSuccess = true,
				message = message,
				launchResult = launchResult,
			),
		)

		lastStatusLine = ""
	}

	override fun onProgressEvent(event: ProgressEvent) {
		val act = checkActivity("onProgressEvent") ?: return

		if (event is TransformCountEvent) {
			showTransformProgress(act, event.count)
		}

		if (event is ProjectConfigurationStartEvent || event is TaskStartEvent) {
			showGradleStatus(act, event.descriptor.displayName)
		}

		if (isAnnotated(event)) {
			act.recordMetricsAnnotation(event.descriptor.displayName)
		}
	}

	private fun showGradleStatus(
		act: EditorHandlerActivity,
		text: String,
	) {
		if (countHoldActive && transformLineShown) {
			heldStatus = text
			return
		}
		heldStatus = null
		transformLineShown = false
		act.setStatus(text)
	}

	private fun transformRunKind(buildInfo: BuildInfo): TransformRunKind =
		if (buildInfo.buildId.runType == BuildRunType.ProjectSync) TransformRunKind.SYNC else TransformRunKind.BUILD

	private fun currentProjectDir(): File? =
		IProjectManager
			.getInstance()
			.projectDirPath
			.takeIf { it.isNotBlank() }
			?.let(::File)

	private fun showTransformProgress(
		act: EditorHandlerActivity,
		count: Int,
	) {
		val progress = act.editorViewModel.transformProgress
		// Recorded even when late: the slot frees off the main thread, so a count queued before onBuildSuccessful
		// can run after it frees, and onBuildSuccessful saves the last recorded count as the stored total.
		progress.onCount(count, SystemClock.elapsedRealtime())
		// Not drawn, though: with the result line already handled, a late count would stay on screen.
		if (buildInProgress() == false) return
		// The final count can arrive after Gradle's BUILD SUCCESSFUL/FAILED line, which keeps the status line.
		if (lastStatusLine.isEmpty()) {
			act.setStatus(transformLineText(act))
			transformLineShown = true
			transformTicker.removeCallbacks(transformTick)
			transformTicker.postDelayed(transformTick, TRANSFORM_TICK_MS)
			countHoldActive = true
			transformTicker.removeCallbacks(countHoldEnd)
			transformTicker.postDelayed(countHoldEnd, TRANSFORM_HOLD_MS)
		}
		if (progress.takeNoticeCheck()) showTransformNoticeOncePerUpdate(act)
	}

	/** The transform line as of now, for a new count and for the once-a-second redraw alike. */
	private fun transformLineText(act: EditorHandlerActivity): String {
		val status = act.editorViewModel.transformProgress.snapshot(SystemClock.elapsedRealtime())
		val formatter =
			transformFormatter
				?: TransformStatusFormatter(ResourceTransformStatusStrings(act), act.resources.configuration.locales[0])
					.also { transformFormatter = it }
		return formatter.format(status.count, status.expectedTotal, status.elapsedMs, status.timeLeft)
	}

	private fun stopTransformLine() {
		transformLineShown = false
		transformLineBlanked = false
		transformTicker.removeCallbacks(transformTick)
		countHoldActive = false
		heldStatus = null
		transformTicker.removeCallbacks(countHoldEnd)
	}

	/** A Flashbar, which does not block, unlike showFirstBuildNotice. */
	private fun showTransformNoticeOncePerUpdate(act: EditorHandlerActivity) {
		val info = act.packageManager.getPackageInfo(act.packageName, 0) // Our own package: always found.
		val stored = GeneralPreferences.transformNoticeUpdateTime
		if (stored == info.lastUpdateTime) return
		GeneralPreferences.transformNoticeUpdateTime = info.lastUpdateTime
		// After cleared storage the first-build notice already explains the wait.
		if (GeneralPreferences.isFirstBuild) return
		if (TransformProgress.shouldShowNotice(stored, info.lastUpdateTime, info.firstInstallTime)) {
			act
				.flashbarBuilder(duration = noticeDurationMs(act))
				.infoIcon()
				.message(act.getString(string.msg_transform_notice))
				.showOnUiThread()
		}
	}

	/** Long enough to read a sentence, and longer where the user asked the system for more time. */
	private fun noticeDurationMs(act: EditorHandlerActivity): Long {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return TRANSFORM_NOTICE_MS
		val manager = act.getSystemService(AccessibilityManager::class.java) ?: return TRANSFORM_NOTICE_MS
		return manager
			.getRecommendedTimeoutMillis(TRANSFORM_NOTICE_MS.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT)
			.toLong()
	}

	/**
	 * Whether [event] is one the metrics charts annotate (ADFA-5486).
	 *
	 * Task starts and stops, and nothing else. Gradle emits these far faster than a chart can show
	 * them -- dozens a second during configuration -- so the store throttles to one every five
	 * seconds and keeps the first of each quiet period.
	 *
	 * Separated from [onProgressEvent] so the decision can be tested: that method needs a live
	 * activity before it reaches this point, and returns early without one.
	 */
	@VisibleForTesting
	internal fun isAnnotated(event: ProgressEvent): Boolean = event is TaskStartEvent || event is TaskFinishEvent

	override fun onBuildFailed(
		tasks: List<String?>,
		failure: TaskExecutionResult.Failure?,
	) {
		// Read before stopping: if the line still shows the transforms, Gradle printed no result line.
		val transformLineWasShown = transformLineShown || transformLineBlanked
		stopTransformLine()
		val act = checkActivity("onBuildFailed") ?: return

		val cancelled = isCancelled(failure)

		if (annotatedBuild) {
			// A build the user stopped arrives through this same callback. Marking it as a failure
			// would report their own deliberate action back to them in the error colour.
			act.recordBuildAnnotation(outcomeKind(failure))
		}
		annotatedBuild = false

		analyzeCurrentFile()
		GeneralPreferences.isFirstBuild = false
		act.editorViewModel.isBuildInProgress = false
		// Everything this method says, not only the chart marker. The annotation was fixed first
		// and the three reports beside it were not, so a user who pressed Stop still got a red
		// "Build failed" bar, a "Build failed" notification and an isSuccess=false result -- their
		// own action read back to them as an error in every place but one.
		val cancelledText = act.getString(R.string.info_build_cancelled)
		if (cancelled) {
			act.flashInfo(R.string.info_build_cancelled)
			// The status line under the output too. Gradle prints "BUILD FAILED" for a cancelled
			// build like any other, and [onOutput] copies that line into the label, so the label
			// sat there contradicting the bar that had just said the build was stopped. This runs
			// after onOutput, so it has the last word.
			act.setStatus(cancelledText)
		} else {
			act.flashError(R.string.build_status_failed)
			// No result line came, so the label would still say "Preparing libraries".
			if (transformLineWasShown) act.setStatus(act.getString(R.string.build_status_failed))
		}

		// Hand-back (ADFA-4128): even a FAILED build can have rewritten outputs of the
		// modules that DID compile; a live quick-build session must refresh its baseline
		// either way.
		act.onExternalGradleBuildFinished()

		val message = failureMessage(failure, cancelledText)

		// The plugin API has no way to say "cancelled" -- IdeServices.onBuildFailed takes an error
		// string and nothing else -- so the message is the whole of what a plugin can be told.
		pluginBuildService?.notifyBuildFailed(message)

		act.notifyBuildResult(BuildResult(isSuccess = false, message = message, launchResult = null))

		lastStatusLine = ""
	}

	override fun onOutput(line: String?) {
		val act = checkActivity("onOutput") ?: return
		line?.let { raw ->
			val formattedOutput = formatOutput(raw)
			act.appendBuildOutput(formattedOutput)
			if (raw.contains("BUILD SUCCESSFUL") || raw.contains("BUILD FAILED")) {
				act.setStatus(raw)
				lastStatusLine = raw
				stopTransformLine()
			}
		}
	}

	/**
	 * Prefixes every non-blank line of [raw] with the timing prefix. Blank lines are kept
	 * unprefixed so separator lines stay blank, and the trailing newline is preserved as-is.
	 */
	private fun formatOutput(raw: String): String {
		val nowWallClock = System.currentTimeMillis()
		val nowMonotonic = SystemClock.elapsedRealtime()
		val stepDeltaMs = maxOf(0L, nowMonotonic - lastOutputTimeMs)
		lastOutputTimeMs = nowMonotonic

		val prefix = BuildOutputViewModel.formatLinePrefix(nowWallClock, stepDeltaMs)
		val hadTrailingNewline = raw.endsWith("\n")
		val body = if (hadTrailingNewline) raw.dropLast(1) else raw
		val prefixed =
			body.lineSequence().joinToString("\n") { line ->
				if (line.isEmpty()) line else prefix + line
			}
		return if (hadTrailingNewline) prefixed + "\n" else prefixed
	}

	private fun analyzeCurrentFile() {
		checkActivity("analyzeCurrentFile") ?: return

		val editorView = activityOrNull?.getCurrentEditor()
		if (editorView != null) {
			val editor = editorView.editor
			editor?.analyze()
		}
	}

	private fun checkActivity(action: String): EditorHandlerActivity? {
		if (!enabled) return null

		return activityOrNull.also {
			if (it == null) {
				log.warn("[{}] Activity reference has been destroyed!", action)
				enabled = false
			}
		}
	}
}
