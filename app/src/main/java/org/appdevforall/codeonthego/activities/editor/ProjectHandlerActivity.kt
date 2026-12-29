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

package org.appdevforall.codeonthego.activities.editor

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.system.ErrnoException
import android.system.OsConstants
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.ViewGroup.MarginLayoutParams
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import androidx.activity.viewModels
import androidx.annotation.GravityInt
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import io.github.rosemoe.sora.text.ICUUtils
import io.github.rosemoe.sora.util.IntPair
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.adfa.constants.CONTENT_KEY
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem.Location.EDITOR_FIND_ACTION_MENU
import org.appdevforall.codeonthego.actions.ActionsRegistry.Companion.getInstance
import org.appdevforall.codeonthego.actions.build.QuickBuildAction
import org.appdevforall.codeonthego.actions.etc.FindInFileAction
import org.appdevforall.codeonthego.actions.etc.FindInProjectAction
import org.appdevforall.codeonthego.actions.etc.ReplaceInProjectAction
import org.appdevforall.codeonthego.actions.internal.DefaultActionsRegistry
import org.appdevforall.codeonthego.activities.MainActivity
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.databinding.LayoutSearchProjectBinding
import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.fragments.FindActionDialog
import org.appdevforall.codeonthego.fragments.SearchFieldToolbar
import org.appdevforall.codeonthego.fragments.sheets.ProgressSheet
import org.appdevforall.codeonthego.handlers.EditorBuildEventListener
import org.appdevforall.codeonthego.handlers.LspHandler.connectClient
import org.appdevforall.codeonthego.handlers.LspHandler.connectDebugClient
import org.appdevforall.codeonthego.handlers.LspHandler.destroyLanguageServers
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDELanguageClientImpl
import org.appdevforall.codeonthego.lsp.debug.DebugClientConnectionResult
import org.appdevforall.codeonthego.memprof.Memprof
import org.appdevforall.codeonthego.models.EditorIntentExtras
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.models.SearchResult
import org.appdevforall.codeonthego.plugins.extensions.ProjectSearchExtension
import org.appdevforall.codeonthego.plugins.extensions.ProjectSearchRequest
import org.appdevforall.codeonthego.plugins.extensions.ProjectSearchResult
import org.appdevforall.codeonthego.plugins.extensions.ProjectSearchSection
import org.appdevforall.codeonthego.plugins.manager.services.PluginWorkspaceEvents
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.models.buildDir
import org.appdevforall.codeonthego.projects.models.projectDir
import org.appdevforall.codeonthego.quickbuild.AutostartBuild
import org.appdevforall.codeonthego.quickbuild.GenerateSourcesDeferral
import org.appdevforall.codeonthego.quickbuild.GradleQuickBuildProvisioner
import org.appdevforall.codeonthego.quickbuild.QuickBuildBenchHooks
import org.appdevforall.codeonthego.quickbuild.QuickBuildFlash
import org.appdevforall.codeonthego.quickbuild.QuickBuildFlashes
import org.appdevforall.codeonthego.quickbuild.QuickBuildGraphWarmUp
import org.appdevforall.codeonthego.quickbuild.QuickBuildOutputNarrator
import org.appdevforall.codeonthego.quickbuild.QuickBuildPrebuildStagger
import org.appdevforall.codeonthego.quickbuild.QuickBuildStatusBarUpdate
import org.appdevforall.codeonthego.quickbuild.QuickBuildStatusTracker
import org.appdevforall.codeonthego.quickbuild.QuickBuildWontStayUpRestart
import org.appdevforall.codeonthego.quickbuild.quickBuildStatusBarUpdate
import org.appdevforall.codeonthego.quickbuild.resolve
import org.appdevforall.codeonthego.repositories.DebuggerEndpointRepository
import org.appdevforall.codeonthego.repositories.PluginRepository
import org.appdevforall.codeonthego.repositories.PluginStillLoadedException
import org.appdevforall.codeonthego.resources.R.string
import org.appdevforall.codeonthego.search.replace.ReplaceCoordinator
import org.appdevforall.codeonthego.search.replace.ReplaceHost
import org.appdevforall.codeonthego.search.replace.ReplaceSession
import org.appdevforall.codeonthego.search.replace.SkipReason
import org.appdevforall.codeonthego.services.builder.BuildOutputLocation
import org.appdevforall.codeonthego.services.builder.GradleBuildService
import org.appdevforall.codeonthego.services.builder.OldBuildOutput
import org.appdevforall.codeonthego.services.builder.gradleDistributionParams
import org.appdevforall.codeonthego.tooling.api.messages.AndroidInitializationParams
import org.appdevforall.codeonthego.tooling.api.messages.BuildId
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.InitializeProjectParams
import org.appdevforall.codeonthego.tooling.api.messages.result.InitializeResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.BUILD_CANCELLED
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.BUILD_IN_PROGRESS
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.CACHE_READ_ERROR
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_DIRECTORY_INACCESSIBLE
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_DIRECTORY
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_FOUND
import org.appdevforall.codeonthego.tooling.api.messages.result.failure
import org.appdevforall.codeonthego.tooling.api.messages.result.isSuccessful
import org.appdevforall.codeonthego.tooling.api.models.BuildVariantInfo
import org.appdevforall.codeonthego.tooling.api.models.mapToSelectedVariants
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper.SyncReason
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.utils.DURATION_INDEFINITE
import org.appdevforall.codeonthego.utils.DURATION_LONG
import org.appdevforall.codeonthego.utils.DialogUtils.newMaterialDialogBuilder
import org.appdevforall.codeonthego.utils.DialogUtils.showRestartPrompt
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.Experiments
import org.appdevforall.codeonthego.utils.InstallTempFiles
import org.appdevforall.codeonthego.utils.ProjectSearchOptions
import org.appdevforall.codeonthego.utils.RecursiveFileSearcher
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfo
import org.appdevforall.codeonthego.utils.flashInfoLong
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.utils.flashbarBuilder
import org.appdevforall.codeonthego.utils.installFromCopy
import org.appdevforall.codeonthego.utils.onLongPress
import org.appdevforall.codeonthego.utils.resolveAttr
import org.appdevforall.codeonthego.utils.showOnUiThread
import org.appdevforall.codeonthego.utils.withIcon
import org.appdevforall.codeonthego.viewmodel.BottomSheetViewModel
import org.appdevforall.codeonthego.viewmodel.BuildState
import org.appdevforall.codeonthego.viewmodel.BuildVariantsViewModel
import org.appdevforall.codeonthego.viewmodel.BuildViewModel
import org.appdevforall.codeonthego.viewmodel.EditorViewModel.SearchResultSection
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildNotice
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildSessionState
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildStatus
import org.appdevforall.cotg.quickbuild.service.provision.QuickBuildClobberCheck
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildSessionManager
import org.koin.android.ext.android.inject
import org.koin.core.context.GlobalContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.net.SocketException
import java.nio.file.NoSuchFileException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.util.stream.Collectors
import kotlin.coroutines.resume

/** @author Akash Yadav */
@Suppress("MemberVisibilityCanBePrivate")
abstract class ProjectHandlerActivity :
	BaseEditorActivity(),
	ReplaceHost {
	protected val buildVariantsViewModel by viewModels<BuildVariantsViewModel>()
	private val pluginRepository: PluginRepository by inject()
	private val debuggerEndpointRepository: DebuggerEndpointRepository by inject()

	protected var mSearchingProgress: ProgressSheet? = null
	protected var mFindInProjectDialog: AlertDialog? = null
	protected var mReplaceInProjectDialog: AlertDialog? = null
	private val replaceCoordinator by lazy { ReplaceCoordinator(editorFor = { file -> getEditorForFile(file)?.editor }) }
	protected var syncNotificationFlashbar: Flashbar? = null

	/** Whether the relocation banner made its offer, so Not now holds for this screen. */
	private var buildOutputSyncOffered = false

	/** The banner that offer showed, so withdrawing it never dismisses another one. */
	private var buildOutputSyncBanner: Flashbar? = null

	/** Offers again a relocation sync the user asked for while a build held the slot. */
	private var buildOutputSyncDeferral: Job? = null
	private var replaceReportFlashbar: Flashbar? = null

	private val buildViewModel by viewModels<BuildViewModel>()
	protected var initializingFuture: CompletableFuture<out InitializeResult?>? = null

	private val sessionCloser =
		ProjectSessionCloser(
			currentSession = { ProjectManagerImpl.getInstance().currentIndexingServiceManager },
			teardown = ::closeProjectSession,
		)
	private val Throwable?.isFileNotFound: Boolean
		get() =
			this is FileNotFoundException ||
				this is NoSuchFileException ||
				(this is ErrnoException && this.errno == OsConstants.ENOENT)

	val findInProjectDialog: AlertDialog?
		get() = createFindInProjectDialog()

	val replaceInProjectDialog: AlertDialog?
		get() = createFindInProjectDialog(SearchMode.REPLACE)

	fun findActionDialog(actionData: ActionData): FindActionDialog {
		val shouldHideFindInFileAction = editorViewModel.getOpenedFileCount() != 0
		val registry = getInstance() as DefaultActionsRegistry

		return FindActionDialog(
			anchor = content.projectActionsToolbar.findViewById(R.id.menu_container),
			context = this,
			actionData = actionData,
			shouldShowFindInFileAction = shouldHideFindInFileAction,
			onFindInFileClicked = { data ->
				val findInFileAction =
					registry.findAction(
						location = EDITOR_FIND_ACTION_MENU,
						id = FindInFileAction().id,
					)
				if (findInFileAction != null) {
					registry.executeAction(findInFileAction, data)
				}
			},
			onFindInProjectClicked = { data ->
				val findInProjectAction =
					registry.findAction(
						location = EDITOR_FIND_ACTION_MENU,
						id = FindInProjectAction().id,
					)
				if (findInProjectAction != null) {
					registry.executeAction(findInProjectAction, data)
				}
			},
			onReplaceInProjectClicked = { data ->
				val replaceInProjectAction =
					registry.findAction(
						location = EDITOR_FIND_ACTION_MENU,
						id = ReplaceInProjectAction().id,
					)
				if (replaceInProjectAction != null) {
					registry.executeAction(replaceInProjectAction, data)
				}
			},
		)
	}

	protected val mBuildEventListener = EditorBuildEventListener()

	// True once onCreate() has completed past its isFinishing check -- mirrors
	// EditorHandlerActivity.didCompleteLiveOnCreate. super.onCreate() (BaseEditorActivity) may
	// already have called finish() for a doomed instance spun up by a stale deep-link liveness
	// check; finish() doesn't stop execution, so without this flag preDestroy() would unregister
	// the process-wide build-service Lookup entry and shut down the LSP singleton that an
	// actually-live sibling instance still depends on.
	private var didCompleteLiveOnCreate = false

	private val internalBuildObserver =
		Observer<Boolean> { inProgress -> editorViewModel.isInternalBuildInProgress = inProgress }

	companion object {
		private val logger = LoggerFactory.getLogger(ProjectHandlerActivity::class.java)

		const val STATE_KEY_FROM_SAVED_INSTANACE = "ide.editor.isFromSavedInstance"
		const val STATE_KEY_SHOULD_INITIALIZE = "ide.editor.isInitializing"

		private const val PLUGIN_SEARCH_TIMEOUT_SECONDS = 10L

		private fun isCancellation(err: Throwable?): Boolean {
			err ?: return false
			return err is CancellationException || isCancellation(err.cause)
		}

		// Pairs each editor's plugin open report with its close; see initializeProject.
		private val pluginProjectLock = Any()

		/**
		 * Reads the applicationId from the archive, or null when it cannot be read. Catches only
		 * [Exception] and [LinkageError], like the rest of the plugin stack, so a VirtualMachineError
		 * (OutOfMemoryError while the package manager parses the APK) still crashes.
		 */
		internal fun apkApplicationId(
			packageManager: PackageManager,
			apk: File,
		): String? {
			val packageName =
				try {
					packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName
				} catch (e: Exception) {
					logger.warn("Could not read the applicationId of {}", apk, e)
					null
				} catch (e: LinkageError) {
					logger.warn("Could not read the applicationId of {}", apk, e)
					null
				}
			return packageName?.takeIf { it.isNotBlank() }
		}

		/**
		 * Whether to open the project on its saved model after a sync ended in [result]. Only when
		 * missing library JARs were the sole [syncReason]: any other sync ran because that model
		 * can't be used, or because the user asked for it. A null [result] means the tooling server
		 * never answered, so it can't open the model either.
		 */
		internal fun shouldOpenSavedModel(
			syncReason: SyncReason?,
			result: InitializeResult?,
			isClosing: Boolean,
		): Boolean = syncReason == SyncReason.MISSING_LIBRARY_JARS && result is InitializeResult.Failure && !isClosing
	}

	abstract fun doCloseAll()

	abstract fun saveOpenedFiles()

	override fun doDismissSearchProgress() {
		if (mSearchingProgress?.isShowing == true) {
			mSearchingProgress!!.dismiss()
		}
	}

	override fun doOpenHelp() {
		openHelpActivity()
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		// super.onCreate() may have already called finish() for a doomed instance (see
		// EditorHandlerActivity.onCreate's own isFinishing guard for the fuller explanation);
		// finish() doesn't stop execution here, so without this check startServices() below would
		// unconditionally bind a build service and register a listener that preDestroy() will
		// later tear down, corrupting the actually-live sibling instance's state.
		if (isFinishing) {
			return
		}
		didCompleteLiveOnCreate = true

		editorViewModel._isSyncNeeded.observe(this) { isSyncNeeded ->
			if (!isSyncNeeded) {
				// dismiss if already showing
				syncNotificationFlashbar?.dismiss()
				return@observe
			}

			if (syncNotificationFlashbar?.isShowing() == true) {
				// already shown
				return@observe
			}

			notifySyncNeeded()
		}

		observeStates()
		startServices()

		if (intent.getBooleanExtra(EditorIntentExtras.EXTRA_HAS_TEMPLATE_ISSUES, false)) {
			flashError(getString(string.msg_template_warnings))
		}
	}

	/**
	 * Low-spec device support (ADFA-4128): forward the framework signal so a live
	 * Quick Build session can give back the compile daemon's heap under memory pressure.
	 * See [QuickBuildSessionManager.onTrimMemory] for the per-level decision and the
	 * (lazy, auto-healing) re-warm path - nothing else is required here. Genuine memory
	 * pressure is the ONLY thing that reclaims the daemon: backgrounding CoGo (the user
	 * switching to their running proxy app mid-loop) deliberately keeps it warm, matching
	 * the standard Gradle build daemon's lifetime policy.
	 */
	override fun onTrimMemory(level: Int) {
		super.onTrimMemory(level)
		quickBuildSessionManager()?.onTrimMemory(level)
	}

	private fun observeStates() {
		bindQuickBuildOutput()
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.STARTED) {
				launch {
					buildViewModel.buildState.collect { onBuildStateChanged(it) }
				}
				// The first resolve builds the whole Quick Build graph, and that reads shared
				// preferences and noBackupFilesDir, so it is disk I/O. Do it off the main
				// thread; every main-thread call site reads the built instance or null (see
				// quickBuildSessionManager). Still inside repeatOnLifecycle, so a resolve that
				// failed once is retried on the next return to the editor rather than being
				// cached as null.
				withContext(Dispatchers.IO) { QuickBuildGraphWarmUp.INSTANCE.warmUp() }?.let { quickBuild ->
					// ADFA-4128: the toolbar icon reads the session status
					// pull-style in prepare(); nothing else rebuilds the toolbar when
					// e.g. a watcher-triggered build fails, so push every status
					// change into a menu refresh or the ATTENTION icon never shows.
					// Only the bar and the icon are collected here - the Build Output
					// narration is session-scoped (see [bindQuickBuildOutput]), since a
					// build the user backgrounded CoGo to watch still has to be logged.
					launch {
						// The tracker is an activity field, not a local: this collector is
						// restarted on every onStart and the status replays, so a local would
						// make each return to the editor a first emission and re-stomp
						// whatever wrote the bar meanwhile.
						quickBuild.status.collect { status ->
							invalidateOptionsMenu()
							showQuickBuildStatus(quickBuildStatusTracker.previous, status)
							quickBuildStatusTracker.record(status)
						}
					}
					launch {
						quickBuild.userMessages.collect { flashError(it.resolve(this@ProjectHandlerActivity)) }
					}
					launch {
						// Session messages whose copy lives here rather than in
						// :quickbuild:core (it has no R). Deliberately NOT the error channel,
						// which flashes everything red: each notice picks its own tone, so a
						// build the user chose to stop does not read as a failure while a
						// reload that keeps crashing does.
						quickBuild.notices.collect { notice ->
							when (notice) {
								QuickBuildNotice.BUILD_CANCELLED -> {
									flashInfoLong(getString(string.info_build_cancelled))
								}

								QuickBuildNotice.RELOAD_CRASHED -> {
									flashError(getString(string.quick_build_reload_crashed, getString(string.app_name)))
								}

								QuickBuildNotice.RELINK_STUCK -> {
									flashError(getString(string.quick_build_relink_stuck))
								}

								QuickBuildNotice.TEST_SOURCE_IGNORED -> {
									// Nothing went wrong - the save landed, it just is not
									// something any build could deploy.
									flashInfoLong(getString(string.quick_build_test_source_ignored))
								}

								QuickBuildNotice.STALE_COMPONENT_HELPERS -> {
									// The deploy worked, so this is advisory, not an error.
									flashInfoLong(getString(string.quick_build_stale_component_helpers))
								}

								QuickBuildNotice.PROXY_APP_WONT_STAY_UP -> {
									// The one notice that gets a dialog: the user is in a closed
									// loop (saving cannot help, relaunching restarts the crash),
									// and the only way out is an action buried in a long-press
									// menu. A flash they can miss would leave them stuck.
									showProxyAppWontStayUpDialog()
								}
							}
						}
					}
				}
			}
		}
	}

	/**
	 * Hands the Build Output pane to the session-scoped narrator (ADFA-4128), and takes it back
	 * when this activity is destroyed.
	 *
	 * Deliberately not a `repeatOnLifecycle` collector: the pane is a log, and a build that ran
	 * while the user was in their app - the whole point of a live-reload loop - has to appear in
	 * it too. Lines produced between the unbind and the next bind are held by the narrator.
	 *
	 * Resolving the narrator does not resolve the session manager, so this keeps the graph's
	 * "nothing spawns until the first tap" property.
	 */
	private fun bindQuickBuildOutput() {
		val narrator = quickBuildOutputNarrator() ?: return
		val sink: (String) -> Unit = ::appendBuildOutput
		narrator.bind(sink)
		lifecycle.addObserver(
			object : DefaultLifecycleObserver {
				override fun onDestroy(owner: LifecycleOwner) {
					narrator.unbind(sink)
					// After the unbind, not beside restartSession() in onPause: the narrator
					// delivers in order on its own scope, so a reset before the unbind cleared an
					// empty queue while the pane was still bound, and the teardown's lines then
					// queued for the next project. Only when the project is closing - a recreated
					// activity binds again and wants the lines produced in between.
					if (isDestroying) {
						// Discarding lasts until this project's teardown stops narrating, not until
						// the next bind: the next project's activity binds its pane in onCreate,
						// while the cancel of this project's proxy app build is still fire-and-forget
						// in flight and its progress listener still firing.
						val closing = quickBuildSessionManager()
						narrator.reset(untilQuiet = { closing?.awaitTeardown() })
					}
				}
			},
		)
	}

	/**
	 * The Quick Build Build Output narrator (ADFA-4128), or null when the feature is off.
	 * Gated exactly like [quickBuildSessionManager].
	 */
	private fun quickBuildOutputNarrator(): QuickBuildOutputNarrator? {
		if (!Experiments.isOn(Experiment.QUICK_BUILD)) {
			return null
		}
		return runCatching { GlobalContext.get().get<QuickBuildOutputNarrator>() }
			.onFailure { logger.error("Quick Build output narrator unavailable", it) }
			.getOrNull()
	}

	/**
	 * Offers the one action that clears a proxy app which will not stay open.
	 *
	 * A dialog rather than a flash because every other affordance the user would reach for is a
	 * dead end - saving rebuilds a payload with nowhere to land, and the deploy failure's own
	 * "relaunch to reconnect" restarts the same crash. Restart session rebuilds and reinstalls the
	 * proxy app, which is what actually replaces the broken one - and is what this dialog's copy
	 * promises, so it must not stop at Idle and wait for a tap the user has no reason to expect.
	 *
	 * Dismissible: the user may prefer to fix their startup crash first and restart afterwards,
	 * and the notice is raised again if the streak continues past a success.
	 */
	private fun showProxyAppWontStayUpDialog() {
		if (isFinishing || isDestroyed) {
			return
		}
		val shown =
			newMaterialDialogBuilder(this)
				.setTitle(string.quick_build_wont_stay_up_title)
				.setMessage(string.quick_build_wont_stay_up_message)
				.setPositiveButton(string.quick_build_wont_stay_up_restart, null)
				.setNegativeButton(string.quick_build_wont_stay_up_dismiss) { dialog, _ ->
					dialog.dismiss()
				}.show()
		val restart =
			QuickBuildWontStayUpRestart(
				// Same gate as the toolbar button and the Restart session row: while a standard
				// Gradle build holds the slot, the restart tears the warm session down and the
				// reprovision is then refused as slot-busy, so the user loses the session and is
				// told to wait. Read per tap, since the dialog outlives any one reading of it.
				isBlockedByStandardBuild = QuickBuildAction::isBlockedByStandardBuild,
				explainBlocked = { flashInfoLong(getString(string.quick_build_standard_build_in_progress)) },
				restartAndReprovision = { quickBuildSessionManager()?.restartSessionAndReprovision() },
				dismiss = shown::dismiss,
			)
		// Listener set on the button rather than through setPositiveButton, because the builder's
		// listener runs after Material has already dismissed: a tap that could not act has to
		// leave the notice up for the tap that can.
		shown.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { restart.onTapped() }
	}

	/**
	 * Narrates the session's main stages on the same status line the standard build uses -
	 * provisioning, compiling, reloaded generation N, BUILD FAILED - so a Quick Build reads
	 * down there the way a Gradle build's task lines do.
	 *
	 * The mapping itself is the pure [quickBuildStatusBarUpdate]; this only applies it. A landed
	 * build always overwrites a failure line, so BUILD FAILED can never outlive the failure.
	 *
	 * Only clears a status line it wrote itself, so it cannot wipe a project-init or
	 * plugin-install message that landed while the session had nothing to say.
	 */
	private fun showQuickBuildStatus(
		previous: QuickBuildStatus?,
		status: QuickBuildStatus,
	) {
		when (val update = quickBuildStatusBarUpdate(previous, status)) {
			is QuickBuildStatusBarUpdate.Show -> {
				if (!update.onlyIfOwned || ownsQuickBuildStatus) {
					// setStatus resets ownership (any caller takes the bar over); reclaim it.
					setStatus(getString(update.text, *update.args.toTypedArray()))
					ownsQuickBuildStatus = true
					// After setStatus, which drops any tap the line had.
					update.tapLabel?.let { label ->
						contentOrNull?.bottomSheet?.setStatusTap(getString(label), ::onQuickBuildStatusLineTapped)
					}
				}
			}

			QuickBuildStatusBarUpdate.Clear -> {
				if (ownsQuickBuildStatus) {
					ownsQuickBuildStatus = false
					setStatus("")
				}
			}

			null -> {
				// Not news - leave whatever is showing alone.
			}
		}

		// The status line and the toolbar icon are both easy to miss while typing, so a failure
		// and the build that clears it also get the same flashbar a standard build raises.
		when (val flash = quickBuildFlashes.next(previous, status)) {
			is QuickBuildFlash.Failure -> {
				flashError(flash.text)
			}

			is QuickBuildFlash.Recovery -> {
				flashSuccess(flash.text)
			}

			null -> {
				// Not news - no bar.
			}
		}
	}

	private fun onBuildStateChanged(state: BuildState) {
		// ADFA-4128: closes out an autostarted standard build's measurement. Always false in
		// a release build, where nothing can autostart one.
		val suppressInstall =
			QuickBuildBenchHooks.standardBuildEnded(
				isTerminal = state !is BuildState.InProgress,
				isSuccess =
					state is BuildState.AwaitingInstall ||
						state is BuildState.Success ||
						state is BuildState.AwaitingPluginInstall,
			)
		editorViewModel.isBuildInProgress = (state is BuildState.InProgress)
		when (state) {
			is BuildState.Idle -> {
				// Nothing to do, build is finished or not started.
			}

			is BuildState.InProgress -> {
				setStatus(getString(R.string.status_building))
			}

			is BuildState.Success -> {
				flashSuccess(state.message)
			}

			is BuildState.Error -> {
				flashError(state.reason)
				// The StateFlow replays its value to every re-collect on lifecycle START;
				// consuming after one display stops a stale failure re-flashing on every
				// return to the app.
				buildViewModel.errorDisplayed()
			}

			is BuildState.AwaitingInstall -> {
				// An autostarted standard build's measurement ends at the build result, and
				// an unattended run must not pop the install dialog.
				if (!suppressInstall) {
					installApk(state)
				}
				buildViewModel.installationAttempted()
			}

			is BuildState.AwaitingPluginInstall -> {
				showPluginInstallDialog(state.cgpFile)
			}
		}
		// Refresh the toolbar icons (e.g., the run/stop button).
		invalidateOptionsMenu()
	}

	/**
	 * Confirm-on-switch (ADFA-4128), install half: Quick Build and Standard Run share the one
	 * package slot (the real applicationId), so this install replaces whatever holds it.
	 *
	 * The Run tap already asked, about the variant it was about to build, so this re-check is
	 * SILENT unless the answer moved while the build ran - which it can, because the APK names
	 * its own package and because an install or uninstall can happen in between. Asking about the
	 * APK rather than the current variant selection is the point: the selection can change during
	 * the build, and then the tap-time question was about a package this install does not touch.
	 */
	private fun installApk(state: BuildState.AwaitingInstall) {
		val clobberCheck = quickBuildClobberCheck()
		if (clobberCheck == null) {
			doInstallApk(state)
			return
		}
		lifecycleScope.launch {
			// installationAttempted() has already reset the build state, so an activity destroyed
			// (rotation) during the IO parse below cancels this coroutine and would silently drop
			// the whole install - a successful build with no install and no message. Until the
			// user has actually decided, the drop path re-arms AwaitingInstall in the surviving
			// ViewModel so the recreated activity retries.
			var dispatched = false
			try {
				// Reading the APK's manifest is disk work, and on emulated storage that is not free.
				val apkApplicationId = withContext(Dispatchers.IO) { apkApplicationId(state.apkFile) }
				if (isDestroyed || isFinishing) {
					return@launch
				}
				// Consumed only once a dispatch is certain enough: the read nulls the answer out,
				// so consuming before the drop paths above would leave the retry with nothing and
				// re-ask a question the tap already answered.
				val answerAtTap = buildViewModel.consumeClobberAnswerAtTap()
				val now =
					quickBuildClobberConfirmation(apkApplicationId, clobberCheck::standardRunNeedsConfirm)
				// The dialog is AWAITED, so this coroutine is still alive while it is up and an
				// activity destroyed under it cancels us into the re-arm below. Setting
				// `dispatched` before showing it instead - or moving it into the dialog callbacks,
				// which run long after this body returns - loses the install on process death and
				// re-arms mid-dialog respectively, and a re-arm mid-dialog loops: the re-armed
				// AwaitingInstall shows a second dialog behind the first.
				val confirmed =
					when (val decision = installTimeClobberConfirmation(answerAtTap, now)) {
						QuickBuildClobberConfirmation.NotNeeded -> {
							true
						}

						QuickBuildClobberConfirmation.NeededForUnknownAppId -> {
							awaitBuildTypeSwitchConfirmation(
								getString(string.quick_build_switch_unknown_app_title),
								getString(string.quick_build_switch_unknown_app_message, getString(string.app_name)),
							)
						}

						is QuickBuildClobberConfirmation.Needed -> {
							awaitBuildTypeSwitchConfirmation(
								getString(string.quick_build_switch_to_standard_title),
								getString(string.quick_build_switch_to_standard_message, decision.applicationId),
							)
						}
					}
				if (isDestroyed || isFinishing) {
					return@launch
				}
				// A decision was reached, so nothing re-arms: a decline is the user's answer, not a
				// dropped install.
				dispatched = true
				if (confirmed) {
					// The Quick Build session's installed baseline is about to be replaced; stop it.
					// Keyed off the re-check rather than off whether a dialog was shown: a tap that
					// already confirmed this exact clobber skips the dialog but still clobbers. Only
					// `Needed` evidences an occupant - `NeededForUnknownAppId` means the APK's own
					// package did not parse, and tearing a healthy session down on that is a
					// transient read costing the user their warm session.
					if (now is QuickBuildClobberConfirmation.Needed) {
						quickBuildSessionManager()?.restartSession()
					}
					doInstallApk(state)
				}
			} finally {
				if (!dispatched) {
					buildViewModel.reArmInstall(state)
				}
			}
		}
	}

	/**
	 * The applicationId of the APK about to be installed, read from the archive itself.
	 *
	 * This is what makes the install-time check ask about the right package: the build's own
	 * output names it, so no amount of variant switching during the build can move it. Null when
	 * the archive cannot be parsed, which the caller treats as an unknown occupant and asks about.
	 *
	 * It parses with the application's package manager, as [pendingInstallNote] does: it runs on an IO
	 * thread, and the activity's package manager holds the activity's context, which the platform parser
	 * may keep on that thread (ADFA-7564).
	 *
	 * @param apk the built APK; parsed with the package manager, so it must exist on disk.
	 */
	private fun apkApplicationId(apk: File): String? = apkApplicationId(applicationContext.packageManager, apk)

	/**
	 * Notes the install of [apk] as the open project's for the SQLite debugger pairing (ADFA-7137), or null when no
	 * project is open. It runs on the install's IO thread before the session is committed, and
	 * InstallationResultReceiver pairs the app when that session succeeds. When the APK's application ID cannot be
	 * read, nothing is noted, and the app's next launch from the project pairs it. Captures no Activity: the install
	 * outlives a recreated one.
	 */
	private fun pendingInstallNote(apk: File): ((sessionId: Int) -> Unit)? {
		val projectDirPath = IProjectManager.getInstance().projectDirPath
		if (projectDirPath.isBlank()) return null
		val projectDir = File(projectDirPath)
		val repository = debuggerEndpointRepository
		val packageManager = applicationContext.packageManager
		return { sessionId ->
			apkApplicationId(packageManager, apk)?.let { repository.notePendingInstall(sessionId, projectDir, it) }
		}
	}

	private fun doInstallApk(state: BuildState.AwaitingInstall) {
		apkInstallationViewModel.installApk(
			context = this,
			apk = state.apkFile,
			launchInDebugMode = state.launchInDebugMode,
			beforeCommit = pendingInstallNote(state.apkFile),
			onCommitFailed = debuggerEndpointRepository::discardPendingInstall,
		)

		if (state.launchProfilerAfterInstall) {
			// The "Profile" action built a profileable APK and just launched it; surface the
			// Profiler tab so the user can immediately profile the running app.
			bottomSheetViewModel.setSheetState(
				sheetState = BottomSheetBehavior.STATE_EXPANDED,
				currentTab = BottomSheetViewModel.TAB_PROFILER,
			)
		}
	}

	/**
	 * The Quick Build session manager (ADFA-4128), or null when the feature is off.
	 * Gated exactly like the action's registration in EditorActivityActions - the
	 * experiments flag only, no SDK check: Quick Build works from API 28, where a degraded
	 * resource shim covers 28/29.
	 *
	 * Resolving the Koin singleton is NOT cheap and it is not inert. Construction reads
	 * shared preferences (the history store) and the scratch root (noBackupFilesDir), so it
	 * does disk I/O, and QuickBuildSessionManager's init block installs the daemon death
	 * listener and five coroutines on the session executor. What still waits for the first
	 * tap is the daemon process and the host service binding, not the graph.
	 *
	 * [observeStates] therefore does the one resolve that may build the graph, off the main
	 * thread, through [QuickBuildGraphWarmUp]. This accessor never resolves: it returns the
	 * built manager or null, so none of its main-thread callers - onTrimMemory,
	 * onBuildServiceConnected, onPause (restartSession and the narrator reset),
	 * onExternalGradleBuildFinished, onResume (onHostForegrounded), the clobber and won't-stay-up dialogs,
	 * the prebuild stagger's sessionIsLive, EditorHandlerActivity's dropdown and onFileSaved,
	 * QuickBuildAction.prepare() - can be the one that builds it, however early they run. A null
	 * before the warm-up finishes means "no session yet", which is true for every one of them.
	 * The two callers that must reach the manager rather than skip - the bench autostart and the
	 * stagger's fire - await the warm-up instead.
	 *
	 * Protected (not private): [EditorHandlerActivity]'s split-button dropdown
	 * calls this too, to trigger a quick build / restart from the long-press menu.
	 */
	protected fun quickBuildSessionManager(): QuickBuildSessionManager? = QuickBuildGraphWarmUp.INSTANCE.sessionManagerOrNull

	/**
	 * ADFA-4128 benchmark: a bench re-open of the ALREADY-OPEN project arrives here
	 * (single-top editor), not through project init. Claim + fire, mirroring the
	 * [onProjectInitialized] claim site. While the project is still initializing the
	 * latch is left armed - the init-path claim will consume it. The standard-mode path
	 * exists so the harness can measure a post-edit INCREMENTAL standard build on the
	 * warm Gradle daemon (a force-stop + fresh open would cold-start the daemon).
	 *
	 * Only for the project this activity has initialized. The bench trampoline moves
	 * `IProjectManager.projectPath` to the intent's project before starting the editor, so that
	 * global cannot tell a re-open from a switch; the synced workspace can. An intent for a
	 * different project leaves the latch armed for the init-path claim that follows a real
	 * switch, instead of firing a tap against this project's module model.
	 */
	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		if (!QuickBuildBenchHooks.isEnabled || editorViewModel.isInitializing) return
		val target = intent.getStringExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)
		if (target != null && !isInitializedProject(target)) {
			logger.warn("Bench re-open of {} while another project is initialized; leaving the autostart armed", target)
			return
		}
		fireAutostart(claimAutostart())
	}

	/**
	 * Whether [path] is the root of the project the current workspace was synced for. False
	 * before the first sync and when either path cannot be canonicalised.
	 */
	private fun isInitializedProject(path: String): Boolean {
		val root =
			IProjectManager
				.getInstance()
				.workspace
				?.rootProject
				?.delegate
				?.projectDir ?: return false
		return runCatching { root.canonicalPath == File(path).canonicalPath }.getOrDefault(false)
	}

	/**
	 * Whether Quick Build's text is what the status line currently shows. Cleared by every
	 * [doSetStatus] call (whoever writes the bar owns it - every write lands there, the
	 * debugger's included), re-set by [showQuickBuildStatus] after its own writes. Gates
	 * session-end clears and passive refreshes so they never wipe another writer's line - a
	 * build's result stays up until the next build starts.
	 */
	private var ownsQuickBuildStatus = false

	/**
	 * The status the bar was last told about. Lives here rather than in the collector so a
	 * re-subscription is not read as a first emission; see [QuickBuildStatusTracker].
	 */
	private val quickBuildStatusTracker = QuickBuildStatusTracker()

	/**
	 * Decides which Quick Build outcomes get a flashbar over the editor. Holds the one bit of
	 * history that decision needs (see [QuickBuildFlashes]), so it must outlive a single status
	 * emission - a per-emission instance would never see a recovery - AND a configuration
	 * change, which is why it lives on the ViewModel rather than here.
	 */
	private val quickBuildFlashes get() = editorViewModel.quickBuildFlashes

	/**
	 * Defers the eager Quick Build prebuild past the project-open contention spike (ADFA-4128
	 * ANR). On [editorActivityScope] so closing the project drops a still-pending warm-up
	 * outright - the teardown in [onPause] only covers work that already started.
	 */
	private val prebuildStagger = QuickBuildPrebuildStagger(editorActivityScope)

	/**
	 * Claims a pending benchmark autostart for the open project (ADFA-4128), or
	 * [AutostartBuild.NONE] when nothing is armed - which is always the case in a release
	 * build, where [QuickBuildBenchHooks] is the no-op twin. One-shot, matched by canonical
	 * path, so an unrelated project open never consumes the latch.
	 */
	private fun claimAutostart(): AutostartBuild {
		if (!QuickBuildBenchHooks.isEnabled) {
			return AutostartBuild.NONE
		}
		val canonical =
			runCatching { File(IProjectManager.getInstance().projectDirPath).canonicalPath }.getOrNull()
				?: return AutostartBuild.NONE
		return QuickBuildBenchHooks.claimAutostart(canonical)
	}

	/**
	 * Fires the build a claimed autostart asked for, in place of the human's first tap. The
	 * Quick Build arm awaits the graph warm-up rather than reading the built-or-null accessor:
	 * a tap that quietly skipped because the warm-up was still running would lose the run.
	 */
	private fun fireAutostart(autostart: AutostartBuild) {
		when (autostart) {
			AutostartBuild.QUICK_BUILD -> {
				lifecycleScope.launch { QuickBuildGraphWarmUp.INSTANCE.await()?.onQuickBuildTapped() }
			}

			AutostartBuild.STANDARD -> {
				fireAutostartStandardBuild()
			}

			AutostartBuild.NONE -> {}
		}
	}

	/**
	 * [AutostartBuild.STANDARD]: fires the standard Run build exactly as the toolbar action
	 * would for a single-application project, stamping benchmark events around it so the
	 * harness reads the build duration. The post-build install is suppressed in
	 * [onBuildStateChanged] - the measurement ends at the build result, and an unattended run
	 * must not pop an install dialog.
	 */
	private fun fireAutostartStandardBuild() {
		val module = IProjectManager.getInstance().getAndroidAppModules().firstOrNull()
		val variant = module?.getSelectedVariant()
		if (module == null || variant == null) {
			logger.warn("Autostart standard build: no application module/variant to build")
			return
		}
		// Armed from inside the build, not before the call: runQuickBuild refuses a request
		// while another build holds the slot and publishes no state for it, so a latch armed
		// here would stay armed until the USER's next build ended - and consume that build's
		// install as a bench suppression. beforeBuild runs only once the slot is claimed.
		buildViewModel.runQuickBuild(
			module,
			variant,
			launchInDebugMode = false,
			beforeBuild = {
				QuickBuildBenchHooks.standardBuildStarted(
					projectPath = IProjectManager.getInstance().projectDirPath,
					modulePath = module.path,
					variantName = variant.name,
				)
			},
		)
	}

	/**
	 * The Quick Build confirm-on-switch check (ADFA-4128), or null when the feature is off.
	 * Gated exactly like [quickBuildSessionManager].
	 */
	protected fun quickBuildClobberCheck(): QuickBuildClobberCheck? {
		if (!Experiments.isOn(Experiment.QUICK_BUILD)) {
			return null
		}
		return runCatching { GlobalContext.get().get<QuickBuildClobberCheck>() }
			.onFailure { logger.error("Quick Build clobber check unavailable", it) }
			.getOrNull()
	}

	/**
	 * Quick Build install gate (ADFA-4128): the proxy app installs under the project's real
	 * applicationId. When a different build (the Standard Run app) currently occupies that
	 * id, installing the proxy app replaces it, so confirm first. A third-party occupant
	 * (different signing cert) is caught authoritatively by the provisioner's signature check,
	 * which refuses rather than clobbers.
	 *
	 * Call on the main thread: true when the build may proceed, false when the user declined to
	 * replace the installed app.
	 */
	suspend fun awaitQuickBuildClobberConfirmed(): Boolean {
		// No check means the feature is off, and with it off no proxy app can exist to be
		// replaced - the only branch here that may skip the confirmation.
		val clobberCheck = quickBuildClobberCheck() ?: return true
		return when (
			val decision =
				quickBuildClobberConfirmation(
					projectRealApplicationId(),
					clobberCheck::quickBuildNeedsConfirm,
				)
		) {
			QuickBuildClobberConfirmation.NotNeeded -> {
				true
			}

			QuickBuildClobberConfirmation.NeededForUnknownAppId -> {
				confirmUnknownOccupantSwitch()
			}

			is QuickBuildClobberConfirmation.Needed -> {
				awaitBuildTypeSwitchConfirmation(
					getString(string.quick_build_switch_to_quick_title),
					getString(string.quick_build_switch_to_quick_message, decision.applicationId),
				)
			}
		}
	}

	/**
	 * Standard Run install gate (ADFA-4128), tap half: asks BEFORE the build rather than after it.
	 *
	 * A Run that will replace the Quick Build proxy app is worth knowing about while the choice is
	 * still cheap - asking only at install time spends a full Gradle build on a run the user then
	 * cancels. The question is asked about the variant being built as of THIS tap, which is what
	 * the build will produce, so there is no window in which the selection can drift out from
	 * under the question.
	 *
	 * @param applicationId the applicationId of the variant this tap is about to build; null when
	 *   the model names none, which asks rather than assuming the slot is empty.
	 * @param onConfirmed run only if the user accepts, carrying the answer this tap settled so the
	 *   install can tell whether it has since changed.
	 */
	fun ensureStandardRunClobberConfirmed(
		applicationId: String?,
		onConfirmed: (QuickBuildClobberConfirmation) -> Unit,
	) {
		// No check means the feature is off, and with it off no proxy app can exist to be
		// replaced - the only branch here that may skip the confirmation.
		val clobberCheck = quickBuildClobberCheck()
		if (clobberCheck == null) {
			onConfirmed(QuickBuildClobberConfirmation.NotNeeded)
			return
		}
		lifecycleScope.launch(Dispatchers.Main.immediate) {
			ensureStandardRunClobberConfirmedNow(clobberCheck, applicationId, onConfirmed)
		}
	}

	private suspend fun ensureStandardRunClobberConfirmedNow(
		clobberCheck: QuickBuildClobberCheck,
		applicationId: String?,
		onConfirmed: (QuickBuildClobberConfirmation) -> Unit,
	) {
		when (
			val decision =
				quickBuildClobberConfirmation(applicationId, clobberCheck::standardRunNeedsConfirm)
		) {
			QuickBuildClobberConfirmation.NotNeeded -> {
				onConfirmed(decision)
			}

			QuickBuildClobberConfirmation.NeededForUnknownAppId -> {
				if (confirmUnknownOccupantSwitch()) onConfirmed(decision)
			}

			is QuickBuildClobberConfirmation.Needed -> {
				val confirmed =
					awaitBuildTypeSwitchConfirmation(
						getString(string.quick_build_switch_to_standard_title),
						getString(string.quick_build_switch_to_standard_message, decision.applicationId),
					)
				if (confirmed) onConfirmed(decision)
			}
		}
	}

	/**
	 * The confirmation for a clobber we cannot describe: the project's applicationId did not
	 * resolve, so neither dialog's wording (each of which names the id and asserts what holds
	 * it) is true. Asks anyway rather than proceeding - see
	 * [QuickBuildClobberConfirmation.NeededForUnknownAppId].
	 *
	 * @return whether the user confirmed; see [awaitBuildTypeSwitchConfirmation]
	 */
	private suspend fun confirmUnknownOccupantSwitch(): Boolean =
		awaitBuildTypeSwitchConfirmation(
			getString(string.quick_build_switch_unknown_app_title),
			getString(string.quick_build_switch_unknown_app_message, getString(string.app_name)),
		)

	private fun projectRealApplicationId(): String? {
		val projectManager = IProjectManager.getInstance()
		val module =
			projectManager.getAndroidAppModules().firstOrNull()
				?: projectManager.getAndroidModules().firstOrNull()
				?: return null
		return module
			.getSelectedVariant()
			?.mainArtifact
			?.applicationId
			?.takeIf { it.isNotBlank() }
	}

	/**
	 * The confirm-on-switch dialog (ADFA-4128), awaited: switching build type overwrites
	 * whatever currently occupies the project's real applicationId, so the confirm is
	 * destructive-styled and nothing installs before accept. Decline (button, back, or outside
	 * touch) leaves the installed app untouched.
	 *
	 * Awaited rather than callback-shaped so the caller stays alive while the dialog is up: a
	 * destroyed activity cancels the caller at the dialog rather than after it, and the
	 * cancellation takes the dialog down with it.
	 *
	 * @return whether the user confirmed. A dismissal - back, outside touch, or the activity
	 *   taking the window down - reads as a decline, and a cancelled await leaves it to the
	 *   caller's cancellation path.
	 */
	private suspend fun awaitBuildTypeSwitchConfirmation(
		title: String,
		message: String,
	): Boolean =
		suspendCancellableCoroutine { continuation ->
			val dialog =
				showBuildTypeSwitchDialog(title, message) { confirmed ->
					if (continuation.isActive) continuation.resume(confirmed)
				}
			continuation.invokeOnCancellation {
				// The window may already be gone with the activity; dismissing a dialog whose
				// window is not attached throws rather than no-ops.
				runCatching { dialog.dismiss() }
			}
		}

	/**
	 * Shows the dialog and reports the answer exactly once - true on confirm, false on any
	 * dismissal.
	 */
	private fun showBuildTypeSwitchDialog(
		title: String,
		message: String,
		onAnswer: (Boolean) -> Unit,
	): AlertDialog {
		var confirmed = false
		val dialog =
			newMaterialDialogBuilder(this)
				.setTitle(title)
				.setMessage(message)
				.setPositiveButton(string.quick_build_switch_confirm) { d, _ ->
					confirmed = true
					d.dismiss()
				}.setNegativeButton(android.R.string.cancel) { d, _ -> d.dismiss() }
				// One place the answer is reported from, so the confirm and the three decline
				// routes (button, back, outside touch) cannot drift apart.
				.setOnDismissListener { onAnswer(confirmed) }
				.show()
		// Destructive styling: the confirm action replaces an installed app, so it must
		// not read as the default affirmative.
		dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
			resolveAttr(org.appdevforall.codeonthego.resources.R.attr.colorError),
		)
		return dialog
	}

	/**
	 * Hand-back (ADFA-4128): called by [EditorBuildEventListener] whenever ANY
	 * external Gradle build finishes - success OR failure, Run button or "Run Gradle
	 * tasks". Even a failed build can have rewritten build/ outputs of the modules that
	 * DID compile (paths the quick-build watcher deliberately does not watch), so a live
	 * session refreshes its baseline from current disk either way. Over-refreshing is safe: it only
	 * marks the baseline untrusted. The session's own proxy app builds also land here, but
	 * the reducer drops the event in Provisioning/Prebuilding.
	 *
	 * Except the resource-save `generateSources` build: it regenerates nothing the session
	 * compiles against (see [GenerateSourcesDeferral.claimOwnFinishedBuild]), and handing it
	 * back would cost a full recompile for a build the deferral parked to keep out of the
	 * session's way.
	 */
	fun onExternalGradleBuildFinished() {
		if (GenerateSourcesDeferral.finishedBuildWasOwn()) {
			return
		}
		quickBuildSessionManager()?.onStandardRunCompleted()
	}

	private fun showPluginInstallDialog(cgpFile: File) {
		if (!cgpFile.exists()) {
			flashError(getString(string.msg_plugin_file_not_found))
			buildViewModel.pluginInstallationAttempted()
			return
		}
		val pluginName = cgpFile.nameWithoutExtension
		newMaterialDialogBuilder(this)
			.setTitle(string.title_install_plugin)
			.setMessage(getString(string.msg_install_plugin_prompt, pluginName))
			.setPositiveButton(string.btn_install) { dialog, _ ->
				dialog.dismiss()
				installPlugin(cgpFile)
			}.setNegativeButton(string.btn_later) { dialog, _ ->
				dialog.dismiss()
				buildViewModel.pluginInstallationAttempted()
			}.setOnCancelListener {
				buildViewModel.pluginInstallationAttempted()
			}.show()
	}

	private fun installPlugin(cgpFile: File) {
		lifecycleScope.launch {
			setStatus(getString(string.status_installing_plugin))
			// Installing deletes the file it is given. A copy keeps the built plugin for Export.
			val copy = InstallTempFiles.newTempFile(filesDir, "built_plugin", cgpFile.extension)
			val result = installFromCopy(cgpFile, copy) { pluginRepository.installPluginFromFile(it) }
			result
				.onSuccess {
					showRestartPrompt(this@ProjectHandlerActivity)
				}.onFailure { error ->
					flashError(
						if (error is PluginStillLoadedException) {
							getString(string.msg_plugin_install_still_loaded, error.pluginId, getString(string.app_name))
						} else {
							getString(
								string.msg_plugin_install_failed,
								error.message ?: "Unknown error",
							)
						},
					)
				}
			setStatus("")
			buildViewModel.pluginInstallationAttempted()
		}
	}

	override fun onSaveInstanceState(outState: Bundle) {
		super.onSaveInstanceState(outState)
		outState.apply {
			putBoolean(STATE_KEY_SHOULD_INITIALIZE, !editorViewModel.isInitializing)
			putBoolean(STATE_KEY_FROM_SAVED_INSTANACE, true)
		}
	}

	override fun onPause() {
		super.onPause()
		if (!isDestroying) return

		if (didCompleteLiveOnCreate) {
			// The teardown below destroys the project, so a sync finishing after it must not set one up again.
			initializingFuture?.cancel(true)
			initializingFuture = null
			sessionCloser.close()
		} else {
			// A doomed instance must not stop the servers a live sibling uses; preDestroy gates them the same way.
			closeProjectState()
		}
	}

	private fun closeProjectSession() {
		// Only the live editor's teardown reports the close; a doomed instance (onPause) does not.
		synchronized(pluginProjectLock) {
			editorViewModel.pluginOpenedProjectDir?.let { dir ->
				// Reporting to plugins must never stop the editor's teardown.
				runCatching { PluginWorkspaceEvents.getInstance().projectClosed(dir) }
					.onFailure { logger.error("Failed to report a project close to plugins", it) }
			}
			editorViewModel.pluginOpenedProjectDir = null
		}
		stopLanguageServers()
		closeProjectState()
	}

	private fun closeProjectState() {
		// reset these values here
		// sometimes, when the IDE closed and reopened instantly, these values prevent initialization
		// of the project
		ProjectManagerImpl.getInstance().destroy()

		// The Quick Build session manager is a process-wide Koin
		// singleton that outlives this activity, and its provisioner reads
		// IProjectManager.getInstance().projectDirPath fresh at build time rather
		// than a snapshot. Without this, closing a project while its eager prebuild
		// (or a live session) is still in flight lets that work silently keep
		// running once projectPath flips to whatever project opens next - either
		// racing the next project's own prebuild() into a permanent no-op (the
		// reducer treats a second PrebuildRequested while already Prebuilding as a
		// no-op) or building against the wrong directory. restartSession() is a
		// verified no-op when nothing is live (SessionReducerTest: "idle plus
		// SessionRestartRequested is a no-op").
		quickBuildSessionManager()?.restartSession()

		editorViewModel.isInitializing = false
		editorViewModel.isBuildInProgress = false
		editorViewModel.isInternalBuildInProgress = false
	}

	override fun onResume() {
		super.onResume()

		val service =
			Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
		// The USER-visible flag, not the raw one: Quick Build's proxy app build occupies the same
		// Gradle slot on every project open, and latching the raw flag here left the editor
		// stuck showing "building" (progress bar + cancel label) for a build nobody started -
		// and, with its listener suppressed, nothing would ever clear it. That build's progress
		// rides the internal flag instead, which the bracket clears on every exit path.
		editorViewModel.isBuildInProgress = service?.isUserVisibleBuildInProgress == true
		editorViewModel.isInternalBuildInProgress = service?.isInternalBuildInProgress == true
		editorViewModel.isInitializing = initializingFuture?.isDone == false

		// ADFA-4128: a proxy app rebuild reinstall that ran while CoGo was backgrounded never
		// showed its confirm dialog - Android defers the PENDING_USER_ACTION broadcast
		// until the app is foregrounded, and the dialog-owning subscriber
		// (InstallationResultHandler via BaseEditorActivity) is EventBus lifecycle-bound
		// (registered onStart), so the deferred delivery can land before it re-registers.
		// Returning here is the first chance to re-prompt. No-op unless the session is
		// parked awaiting that retry (auto-retries are bounded by the reducer).
		quickBuildSessionManager()?.onHostForegrounded()

		// Before the first initialization there is no synced model to compare the switch with.
		if (initializingFuture?.isDone == true) {
			reconcileBuildOutputSyncOffer(afterInit = false)
		}

		invalidateOptionsMenu()
	}

	/**
	 * ADFA-4930: an existing project's cached model builds into the project folder until its next
	 * sync, and opening it rarely syncs, so offer one, once, and withdraw the offer once the synced
	 * model is relocated, or once a sync can no longer relocate it. This is the first thing an
	 * existing project shows after the update.
	 *
	 * @param afterInit whether a project initialization just finished. It applied any Gradle file
	 *   changes too, so the banner can go even when it also stands for those.
	 */
	private fun reconcileBuildOutputSyncOffer(afterInit: Boolean) {
		activityScope.launch {
			val path = ProjectManagerImpl.getInstance().projectDirPath.takeIf { it.isNotBlank() } ?: return@launch
			val projectDir = File(path)
			val modelRelocated = BuildOutputLocation.modelRelocated(noBackupFilesDir, projectDir)
			val pending =
				BuildOutputLocation.syncPending(modelRelocated) &&
					withContext(Dispatchers.IO) {
						BuildOutputLocation.syncCanRelocate(BuildOutputLocation.treeFor(noBackupFilesDir, projectDir), projectDir)
					}.also { canRelocate ->
						if (!canRelocate) {
							log.info("No relocation sync offered for {}: one already ran, or its tree cannot be written", projectDir)
						}
					}
			withContext(Dispatchers.Main) {
				if (!pending) {
					val banner = buildOutputSyncBanner
					if (banner != null && banner === syncNotificationFlashbar && (afterInit || !editorViewModel.isSyncNeeded)) {
						banner.dismiss()
					}
					buildOutputSyncBanner = null
					buildOutputSyncOffered = false
				} else if (!buildOutputSyncOffered) {
					val shown =
						notifySyncNeeded(
							onConfirm = ::syncForBuildOutput,
							// Short, with a short dismiss label: this banner greets every existing project, and
							// has to keep its Sync button at 2x font scale.
							message = string.msg_sync_build_output_relocate,
							dismissText = string.btn_not_now,
						)
					if (shown) {
						buildOutputSyncOffered = true
						buildOutputSyncBanner = syncNotificationFlashbar
					} else {
						// A build holds the Gradle slot, so no banner can show now; offer again when it ends.
						offerAgainAfterBuild(shown = false)
					}
				}
			}
		}
	}

	/**
	 * ADFA-4930: once a project's model builds into app storage, the output its folder still holds is
	 * stale and takes space, so remove it, once ([OldBuildOutput]). Not while a Quick Build session is
	 * live: it may still use the old model's build directory, and the next initialization will do it.
	 */
	private fun removeOldBuildOutput() {
		activityScope.launch {
			val manager = ProjectManagerImpl.getInstance()
			val projectDir = manager.projectDirPath.takeIf { it.isNotBlank() }?.let(::File) ?: return@launch
			val workspace = manager.workspace ?: return@launch
			if (BuildOutputLocation.modelRelocated(noBackupFilesDir, projectDir, workspace) != true) return@launch
			if (isQuickBuildSessionLive()) return@launch
			val projects = listOf(workspace.rootProject) + workspace.subProjects
			val removed =
				withContext(Dispatchers.IO) {
					OldBuildOutput.removeOnce(
						tree = BuildOutputLocation.treeFor(noBackupFilesDir, projectDir),
						rootDir = workspace.rootProject.projectDir,
						projectDirs = projects.map { it.projectDir },
						buildDirs = projects.map { it.buildDir },
					)
				}
			if (removed > 0) {
				log.info("Removed {} old build output folder(s) from {}", removed, projectDir)
				withContext(Dispatchers.Main) { flashInfoLong(getString(string.msg_old_build_output_removed)) }
			}
		}
	}

	/**
	 * Forgets the offer, so a sync that fails leaves it to be made again on the next resume. While a
	 * build holds the Gradle slot (Quick Build's prebuild starts soon after a project opens), a sync
	 * would be refused and drop the loaded model, so the offer is made again when the build ends.
	 */
	private fun syncForBuildOutput() {
		buildOutputSyncOffered = false
		buildOutputSyncBanner = null
		val service = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
		if (service?.isBuildInProgress == true) {
			flashInfoLong(getString(string.msg_sync_build_output_deferred))
			offerAgainAfterBuild(shown = false)
			return
		}
		initializeProject(forceSync = true)
	}

	/** Offers the relocation sync again once the build holding the Gradle slot ends; see [BuildOutputLocation]. */
	private fun offerAgainAfterBuild(shown: Boolean) {
		val service = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService ?: return
		buildOutputSyncDeferral?.cancel()
		buildOutputSyncDeferral =
			BuildOutputLocation.offerAgainIfBlockedByBuild(shown, activityScope, service.buildSlotBusy) {
				reconcileBuildOutputSyncOffer(afterInit = false)
			}
	}

	/** Prebuilding writes to the current model's build directory; every later state uses the proxy's paths. */
	private fun isQuickBuildSessionLive(): Boolean =
		when (quickBuildSessionManager()?.state?.value) {
			null, is QuickBuildSessionState.Idle, is QuickBuildSessionState.Prebuilding -> false
			else -> true
		}

	private fun isGradleSlotBusy(): Boolean = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)?.isBuildInProgress == true

	override fun preDestroy() {
		syncNotificationFlashbar?.dismiss()
		syncNotificationFlashbar = null
		discardReplaceUndo()

		if (didCompleteLiveOnCreate && isDestroying) {
			releaseServerListener()
			this.initializingFuture?.cancel(true)
			this.initializingFuture = null

			doCloseAll()
		}

		if (didCompleteLiveOnCreate && IDELanguageClientImpl.isInitialized()) {
			if (isDestroying) {
				IDELanguageClientImpl.shutdown()
			} else {
				IDELanguageClientImpl.getInstance().setActivity(null)
			}
		}

		super.preDestroy()

		if (didCompleteLiveOnCreate && !isDestroying) {
			editorViewModel.clearBuildServiceCallback()
		}

		if (didCompleteLiveOnCreate && isDestroying) {
			sessionCloser.close()

			try {
				editorViewModel.unbindBuildService()
			} catch (err: IllegalArgumentException) {
				log.error("Unable to unbind service", err)
			} finally {
				Lookup.getDefault().apply {
					(lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService?)
						?.setEventListener(null)

					unregister(BuildService.KEY_BUILD_SERVICE)
				}

				mBuildEventListener.release()
			}
		}
	}

	fun setStatus(status: CharSequence) {
		setStatus(status, Gravity.CENTER)
	}

	fun setStatus(
		status: CharSequence,
		@GravityInt gravity: Int,
	) {
		doSetStatus(status, gravity)
	}

	/**
	 * Whoever writes the bar owns it: a build's task/result line, or the debugger's, must persist
	 * until the next writer takes the line over, so Quick Build's passive refreshes and its
	 * session-end clear check [ownsQuickBuildStatus]. Cleared here rather than in [setStatus]
	 * because the debugger paths in [BaseEditorActivity] write through this overload directly;
	 * clearing only in [setStatus] let a passive refresh overwrite, or a session end blank, the
	 * debugger's line. [showQuickBuildStatus] re-sets the flag right after its own writes.
	 */
	override fun doSetStatus(
		text: CharSequence,
		gravity: Int,
	) {
		ownsQuickBuildStatus = false
		// A tap belongs to the line that asked for it; the next writer's line is plain text.
		contentOrNull?.bottomSheet?.setStatusTap(null, null)
		super.doSetStatus(text, gravity)
	}

	/**
	 * A tap on a Quick Build status line that asks for one: it does what a tap on the Quick Build
	 * button does, through the same action - runs Quick Build, or, while the button is greyed out,
	 * shows why - so the line cannot promise what the button would not.
	 */
	internal abstract fun onQuickBuildStatusLineTapped()

	fun appendBuildOutput(str: String) {
		if (_binding == null || isDestroyed || isFinishing) return
		content.bottomSheet.appendBuildOut(str)
	}

	fun notifySyncNeeded() {
		notifySyncNeeded {
			// A sync would be refused while a build holds the Gradle slot, and drop the loaded model.
			if (isGradleSlotBusy()) {
				flashInfo(getString(string.msg_sync_after_build))
			} else {
				initializeProject(forceSync = true)
			}
		}
	}

	/**
	 * @param message what the banner says; the default is for changed Gradle files.
	 * @param dismissText the label of the button that dismisses the banner.
	 * @return false when the banner was not shown: no build service, or initializing or building.
	 */
	private fun notifySyncNeeded(
		@StringRes message: Int = string.msg_sync_needed,
		@StringRes dismissText: Int = string.btn_ignore_changes,
		onConfirm: () -> Unit,
	): Boolean {
		val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
		if (buildService == null || editorViewModel.isInitializing || buildService.isBuildInProgress) return false

		activityScope.launch(Dispatchers.Main.immediate) {
			syncNotificationFlashbar?.dismiss()
			syncNotificationFlashbar =
				flashbarBuilder(
					duration = DURATION_INDEFINITE,
					backgroundColor = resolveAttr(R.attr.colorSecondaryContainer),
					messageColor = resolveAttr(R.attr.colorOnSecondaryContainer),
				).withIcon(
					R.drawable.ic_sync,
					colorFilter = resolveAttr(R.attr.colorOnSecondaryContainer),
				).message(message)
					.positiveActionText(string.btn_sync)
					.positiveActionTapListener {
						onConfirm()
						it.dismiss()
					}.negativeActionText(dismissText)
					.negativeActionTapListener(Flashbar::dismiss)
					.build()

			syncNotificationFlashbar?.showOnUiThread()
		}
		return true
	}

	fun startServices() {
		val service =
			Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as GradleBuildService?
		if (editorViewModel.isBoundToBuildSerice && service != null) {
			log.info("Reusing already started Gradle build service")
			attachLanguageClient()
			onGradleBuildServiceConnected(service)
			return
		} else {
			log.info("Binding to Gradle build service...")
		}

		if (editorViewModel.bindBuildService(this, this::onGradleBuildServiceConnected)) {
			log.info("Bind request for Gradle build service was successful...")
		} else {
			log.error("Gradle build service doesn't exist or the IDE is not allowed to access it.")
		}

		lifecycleScope.launch {
			initLspClient()
		}
	}

	fun initializeProject(forceSync: Boolean = false) {
		val currentVariants = buildVariantsViewModel._buildVariants.value

		// no information about the build variants is available
		// a sync uses the saved model's selections, or else the default ones
		if (currentVariants == null) {
			log.debug("No variant selection information available.")
			initializeProject(buildVariants = emptyMap(), forceSync = forceSync)
			return
		}

		// variant selection information is available
		// but there are updated & unsaved variant selections
		// use the updated variant selections to initialize the project
		if (buildVariantsViewModel.updatedBuildVariants.isNotEmpty()) {
			val newSelections = currentVariants.toMutableMap()
			newSelections.putAll(buildVariantsViewModel.updatedBuildVariants)

			val selectedVariants = newSelections.mapToSelectedVariants()
			log.debug(
				"Initializing project with new build variant selections: {}",
				selectedVariants,
			)

			initializeProject(buildVariants = selectedVariants, forceSync = forceSync)
			return
		}

		// variant selection information is available but no variant selections have been updated
		// the user might be trying to sync the project from options menu
		// initialize the project with the existing selected variants
		val selectedVariants = currentVariants.mapToSelectedVariants()
		log.debug("Re-initializing project with existing build variant selections")
		initializeProject(buildVariants = selectedVariants, forceSync = forceSync)
	}

	private fun showToast(message: String) {
		Toast.makeText(this@ProjectHandlerActivity, message, Toast.LENGTH_LONG).show()
	}

	private suspend fun handleMissingProjectDirectory(projectDir: File) =
		withContext(Dispatchers.Main) {
			recentProjectsViewModel.removeProjectFromRecents(projectDir.path)
			showToast(getString(string.msg_project_dir_doesnt_exist))

			val intent =
				Intent(this@ProjectHandlerActivity, MainActivity::class.java).apply {
					addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
				}

			startActivity(intent)
			this@ProjectHandlerActivity.finish()
		}

	/**
	 * Initialize (sync) the project.
	 *
	 * @param buildVariants A map of project paths to the selected build
	 *    variants. When empty, a sync keeps the variants of the saved model.
	 */
	fun initializeProject(
		buildVariants: Map<String, String>,
		forceSync: Boolean = false,
	) = activityScope.launch {
		val manager = ProjectManagerImpl.getInstance()
		val projectDir = File(manager.projectPath)
		if (!projectDir.exists()) {
			log.error("GradleProject directory does not exist. Cannot initialize project")
			handleMissingProjectDirectory(projectDir)
			return@launch
		}
		// As the editor starts opening the project; the sync below does not wait for listeners.
		// A re-sync of the same project is not reported again. Not from an editor already tearing
		// down: a late initialize after its close was reported would reopen a closed project.
		// Under the lock the close takes: this runs on Dispatchers.Default and can race onPause's
		// teardown, which would otherwise read no open project between the report and the record.
		synchronized(pluginProjectLock) {
			if (!isDestroying && !isFinishing) {
				// The directory as plugins heard it, so the close compares it without touching the disk.
				runCatching { PluginWorkspaceEvents.getInstance().projectOpened(projectDir) }
					.onSuccess { editorViewModel.pluginOpenedProjectDir = it }
					.onFailure { logger.error("Failed to report a project open to plugins", it) }
			}
		}

		val syncReason =
			try {
				if (forceSync) null else manager.gradleSyncReason(projectDir)
			} catch (e: Exception) {
				when (e) {
					is FileNotFoundException -> {
						handleMissingProjectDirectory(projectDir)
						return@launch
					}

					else -> {
						throw e
					}
				}
			}

		val needsSync = forceSync || syncReason != null

		withContext(Dispatchers.Main.immediate) {
			preProjectInit()
		}

		val buildService =
			Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
		if (buildService == null) {
			log.error("No build service found. Cannot initialize project.")
			// This init failed before postProjectInit could ever run, so its regardless-of-outcome
			// drain never happens here -- without this, a deep link's pending file navigation stays
			// armed on the intent and fires on the next unrelated successful sync or variant
			// switch, the stale jump that drain exists to prevent. Same for the tooling-server
			// check below. (The handleMissingProjectDirectory returns above don't need it: they
			// finish() this instance, and the request dies with it.)
			withContext(Dispatchers.Main.immediate) { drainPendingFileRequest() }
			return@launch
		}

		if (!buildService.isToolingServerStarted()) {
			flashError(string.msg_tooling_server_unavailable)
			withContext(Dispatchers.Main.immediate) { drainPendingFileRequest() }
			return@launch
		}

		// A cold open has no selections yet, and a sync without any would save the first variant over
		// the user's. Read after the sync check, which discards a model of another schema version.
		val selectedVariants =
			if (needsSync) buildVariants.ifEmpty { ProjectSyncHelper.savedVariantSelections(projectDir) } else buildVariants
		sendInitRequest(buildService, projectDir, selectedVariants, needsSync, syncReason)
	}

	/**
	 * @param syncReason why the project's state calls for a sync; null when it doesn't, or when the
	 *   user forced one.
	 * @param syncFailure how the sync before this request failed, when this one opens the saved model
	 *   in its place.
	 */
	private fun sendInitRequest(
		buildService: GradleBuildService,
		projectDir: File,
		buildVariants: Map<String, String>,
		needsSync: Boolean,
		syncReason: SyncReason?,
		syncFailure: TaskExecutionResult.Failure? = null,
	) {
		log.info("Sending init request to tooling server (needs sync: {})...", needsSync)
		initializingFuture =
			buildService.initializeProject(
				params =
					createProjectInitParams(
						projectDir = projectDir,
						buildVariants = buildVariants,
						needsGradleSync = needsSync,
						buildId = buildService.nextBuildId(BuildRunType.ProjectSync),
					),
			)

		initializingFuture!!.whenCompleteAsync { result, error ->
			releaseServerListener()

			if (result == null || !result.isSuccessful || error != null) {
				if (!isCancellation(error)) {
					log.error("An error occurred initializing the project with Tooling API", error)
				}

				activityScope.launch(context = Dispatchers.Main) {
					// On the main thread, so it can't interleave with onPause's teardown.
					if (shouldOpenSavedModel(syncReason, result, isClosing = isDestroying || isFinishing)) {
						log.info("Sync for missing library JARs failed ({}), opening the saved model", result?.failure)
						withContext(Dispatchers.Default) {
							// No sync reason, so a second failure can't come back here.
							sendInitRequest(
								buildService = buildService,
								projectDir = projectDir,
								buildVariants = buildVariants,
								needsSync = false,
								syncReason = null,
								syncFailure = result?.failure ?: TaskExecutionResult.Failure.UNKNOWN,
							)
						}
						return@launch
					}
					postProjectInit(isSuccessful = false, failure = result?.failure)
				}
				return@whenCompleteAsync
			}

			onProjectInitialized(result as InitializeResult.Success, synced = needsSync, syncFailure = syncFailure)
		}
	}

	private fun createProjectInitParams(
		projectDir: File,
		buildVariants: Map<String, String>,
		needsGradleSync: Boolean,
		buildId: BuildId,
	): InitializeProjectParams =
		InitializeProjectParams(
			directory = projectDir.absolutePath,
			gradleDistribution = gradleDistributionParams,
			androidParams = createAndroidParams(buildVariants),
			needsGradleSync = needsGradleSync,
			buildId = buildId,
		)

	private fun createAndroidParams(buildVariants: Map<String, String>): AndroidInitializationParams {
		if (buildVariants.isEmpty()) {
			return AndroidInitializationParams.DEFAULT
		}

		return AndroidInitializationParams(buildVariants)
	}

	private fun releaseServerListener() {
		// Release reference to server listener in order to prevent memory leak
		(Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService?)
			?.setServerListener(null)
	}

	fun stopLanguageServers() {
		try {
			destroyLanguageServers(isChangingConfigurations)
		} catch (err: Throwable) {
			log.error("Unable to stop editor services. Please report this issue.", err)
		}
	}

	/**
	 * Re-adds the processes the service already knows about to this activity's memory watcher.
	 *
	 * A configuration change replaces the activity and its [MemoryUsageWatcher] but not the service
	 * or the processes it is driving, and both pids are reported on one-shot callbacks that a
	 * replacement listener has already missed -- the tooling server's on the start it did not
	 * request, the daemon's on the build that spawned it. Without this the chart came back after a
	 * rotation plotting the IDE alone, which is the smallest of the three.
	 */
	private fun readoptWatchedProcesses(service: GradleBuildService) {
		val tooling = service.toolingServerPid
		val daemon = service.gradleDaemonPid
		if (tooling == null && daemon == null) {
			return
		}

		logger.info("Re-adopting watched processes: tooling server {}, Gradle daemon {}", tooling, daemon)
		tooling?.let { memoryUsageWatcher.watchProcess(it, PROC_GRADLE_TOOLING) }
		daemon?.let { memoryUsageWatcher.watchProcess(it, PROC_GRADLE_DAEMON) }
		resetMemUsageChart()
	}

	protected fun onGradleBuildServiceConnected(service: GradleBuildService) {
		log.info("Connected to Gradle build service")

		editorViewModel.clearBuildServiceCallback()
		editorViewModel.isBoundToBuildSerice = true
		Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, service)
		service.setEventListener(mBuildEventListener)
		readoptWatchedProcesses(service)

		// A stable observer instance, because this runs again whenever an already-bound service is
		// reused; LiveData ignores a re-add of the same observer for the same owner.
		service.internalBuildInProgress.observe(this, internalBuildObserver)

		if (service.isToolingServerStarted()) {
			if (service.isBuildInProgress) {
				log.info("Skipping project initialization while build is in progress")
				// The third early return that never reaches postProjectInit, and so never reaches its
				// drain -- the same reason initializeProject's two failure returns drain. Cold-opening a
				// project by deep link while a Gradle build is already running otherwise left the
				// PendingFileRequest armed on the intent: the editor never navigated (only a log line),
				// and the request then fired on the first unrelated later sync, yanking the editor to
				// that stale file and line.
				lifecycleScope.launch(Dispatchers.Main.immediate) { drainPendingFileRequest() }
				return
			}
			initializeProject()
			return
		}

		service.startToolingServer { pid ->
			memoryUsageWatcher.watchProcess(pid, PROC_GRADLE_TOOLING)
			// The callback arrives on the tooling server's own thread, and the renderer is
			// @UiThread: rebuild() clears and repopulates a non-thread-safe pid map that the
			// once-a-second sample listener reads on the main thread, so racing it can plot one
			// process's samples on another's line or throw out of the entry loop.
			runOnUiThread { resetMemUsageChart() }

			service.metadata().whenComplete { metadata, err ->
				if (metadata == null || err != null) {
					log.error("Failed to get tooling server metadata")
					return@whenComplete
				}

				if (pid != metadata.pid) {
					log.warn(
						"Tooling server pid mismatch. Expected: {}, Actual: {}. Replacing memory watcher...",
						pid,
						metadata.pid,
					)
					memoryUsageWatcher.watchProcess(metadata.pid, PROC_GRADLE_TOOLING)
					// A CompletableFuture completion thread, for the same reason as above.
					runOnUiThread { resetMemUsageChart() }
				}
			}

			initializeProject()
		}
	}

	/**
	 * @param synced whether this initialization ran a Gradle sync, rather than reading the cached model.
	 * @param syncFailure how the sync failed that the cached model is opened in place of, if one did.
	 */
	protected open fun onProjectInitialized(
		result: InitializeResult.Success,
		synced: Boolean,
		syncFailure: TaskExecutionResult.Failure? = null,
	) {
		// A callback queued before onPause cancelled the future still lands here after the teardown.
		if (!sessionCloser.record { ProjectManagerImpl.getInstance().indexingServiceManager }) {
			log.info("Project closed before its initialization finished, skipping its setup")
			return
		}
		Memprof.mark("sync_complete")
		editorActivityScope.launch(Dispatchers.IO) {
			val manager = ProjectManagerImpl.getInstance()
			val gradleBuildResult =
				Memprof.phase("Parse project model", "cache_parsed") { span ->
					val startMs = if (span.isRecording) System.currentTimeMillis() else 0L
					val parsed = ProjectSyncHelper.readGradleBuild(result.cacheFile)
					if (span.isRecording) {
						span.put("bytes", result.cacheFile.length())
						span.put("durationMs", System.currentTimeMillis() - startMs)
						if (parsed.isFailure) {
							span.put("failed", 1)
						}
					}
					// readGradleBuild returns its failure rather than throwing, so the phase would end as finished.
					if (parsed.isFailure) {
						span.abandon()
					}
					parsed
				}
			if (gradleBuildResult.isFailure) {
				val error = gradleBuildResult.exceptionOrNull()
				log.error("Failed to read project cache", error)

				val isExpectedError = error.isFileNotFound

				if (error != null && !isExpectedError) {
					Sentry.captureException(error)
				}

				withContext(Dispatchers.Main) { postProjectInit(false, CACHE_READ_ERROR) }
				return@launch
			}

			manager.setup(gradleBuildResult.getOrThrow())
			// ADFA-4930: only now that the synced model is loaded. A sync that fails or is cancelled
			// leaves the model as it was, so the relocation offer must stand.
			if (synced) {
				manager.projectDirPath.takeIf { it.isNotBlank() }?.let { path ->
					BuildOutputLocation.recordRelocatingSync(BuildOutputLocation.treeFor(noBackupFilesDir, File(path)))
				}
			}
			manager.notifyProjectUpdate()
			updateBuildVariants(manager.androidBuildVariants)

			withContext(Dispatchers.Main) {
				postProjectInit(isSuccessful = true, failure = syncFailure)
			}
		}
	}

	protected open fun preProjectInit() {
		setStatus(getString(string.msg_initializing_project))
		editorViewModel.isInitializing = true
	}

	/**
	 * @param failure why the initialization failed or, when [isSuccessful], how the sync failed that
	 *   the saved model was opened in place of; null if none did.
	 */
	protected open fun postProjectInit(
		isSuccessful: Boolean,
		failure: TaskExecutionResult.Failure?,
	) {
		val manager = ProjectManagerImpl.getInstance()
		if (!isSuccessful) {
			// Before the project name is resolved, which the cancel path does not use: that lookup
			// walks the workspace model and has a catch-Throwable around it, and a user who pressed
			// Stop should not be waiting on it -- or be affected by it failing.
			//
			// A sync the user stopped is not a failure, and arrives here through the same callback
			// as one. ADFA-5542 fixed that for builds and missed this path, which is the one a
			// cancelled *sync* takes: the user pressed Stop and got an indefinite red "Project
			// initialization failed" for doing so.
			if (failure == BUILD_CANCELLED) {
				val cancelled = getString(string.info_build_cancelled)
				setStatus(cancelled)
				flashInfo(cancelled)
				editorViewModel.isInitializing = false
				return
			}

			// Get project name for error message
			val projectName =
				try {
					val project = manager.workspace?.rootProject
					if (project != null) {
						project.name.takeIf { it.isNotEmpty() }
							?: manager.projectDir.name
					} else {
						manager.projectDir.name
					}
				} catch (th: Throwable) {
					manager.projectDir.name
				}

			val initFailed =
				if (projectName.isNotEmpty()) {
					getString(string.msg_project_initialization_failed_with_name, projectName)
				} else {
					getString(string.msg_project_initialization_failed)
				}
			setStatus(initFailed)

			val msg =
				when (failure) {
					PROJECT_DIRECTORY_INACCESSIBLE -> string.msg_project_dir_inaccessible
					PROJECT_NOT_DIRECTORY -> string.msg_file_is_not_dir
					PROJECT_NOT_FOUND -> string.msg_project_dir_doesnt_exist
					CACHE_READ_ERROR -> string.msg_project_cache_read_failure
					BUILD_IN_PROGRESS -> string.build_in_progress_warning
					else -> null
				}?.let {
					"$initFailed: ${getString(it)}"
				}

			flashError(msg ?: initFailed)

			editorViewModel.isInitializing = false
			return
		}

		initialSetup()
		// The build listener has already flashed a failed or stopped sync; keep it on the status line.
		setStatus(
			getString(
				when (failure) {
					null -> string.msg_project_initialized
					BUILD_CANCELLED -> string.info_build_cancelled
					else -> string.build_status_failed
				},
			),
		)
		editorViewModel.isInitializing = false
		invalidateOptionsMenu()

		reconcileBuildOutputSyncOffer(afterInit = true)
		removeOldBuildOutput()

		// ADFA-4128 benchmark: if the bench trampoline armed an autostart for THIS project,
		// claim it now - the adb-driven stand-in for the human's tap. Claimed BEFORE prebuild
		// so a standard-mode bench build runs alone on the daemon instead of racing the eager
		// proxy app build. Always NONE in a release build.
		val autostart = claimAutostart()

		// ADFA-4128: eager quick-build proxy app build, staggered past the project-open
		// contention spike (sync + both LSP setups + indexing) that starved input dispatch
		// into an ANR on-device - see QuickBuildPrebuildStagger. Fire-and-forget on the
		// session manager's own thread; installs nothing until the first tap, and a tap
		// during the window provisions immediately without waiting for it.
		//
		// Applying a Build Variants selection re-syncs the project and lands here too, so
		// this is also where a live session provisioned for the old variant gets torn down
		// and reprovisioned - the stagger fires that case through immediately, and the
		// variant is read at fire time so a deferred fire compares fresh state.
		if (!autostart.suppressesPrebuild) {
			prebuildStagger.onProjectSynced(
				sessionIsLive = {
					// `is` rather than equality: Idle carries lastStartFailed since B15, and
					// a failed-start Idle is still an idle session for the stagger's purposes.
					val state = quickBuildSessionManager()?.state?.value
					state != null && state !is QuickBuildSessionState.Idle
				},
				fire = {
					// Awaited, not read: a fire that skipped because the warm-up was still running
					// would drop the prebuild for this sync. The stagger launches this on its own
					// scope (the editor activity's), so closing the project drops a fire still
					// waiting on the warm-up, and a throw is caught there rather than cancelling
					// the scope.
					QuickBuildGraphWarmUp.INSTANCE.await()?.onProjectSynced(GradleQuickBuildProvisioner.selectedVariantName())
				},
			)
		}

		fireAutostart(autostart)

		if (mFindInProjectDialog?.isShowing == true) {
			mFindInProjectDialog!!.dismiss()
		}
		if (mReplaceInProjectDialog?.isShowing == true) {
			mReplaceInProjectDialog!!.dismiss()
		}

		mFindInProjectDialog = null // Create the dialog again if needed
		mReplaceInProjectDialog = null
	}

	private fun updateBuildVariants(buildVariants: Map<String, BuildVariantInfo>) {
		// avoid using the 'runOnUiThread' method defined in the activity
		org.appdevforall.codeonthego.tasks.runOnUiThread {
			buildVariantsViewModel.buildVariants = buildVariants
			buildVariantsViewModel.resetUpdatedSelections()
		}
	}

	protected open fun createFindInProjectDialog(mode: SearchMode = SearchMode.FIND): AlertDialog? {
		val manager = ProjectManagerImpl.getInstance()
		if (manager.workspace == null) {
			log.warn("No root project model found. Is the project initialized?")
			flashError(getString(string.msg_project_not_initialized))
			return null
		}

		val moduleDirs =
			try {
				manager.gradleBuild!!
					.subProjectList
					.stream()
					.map { project -> project.projectDir }
					.collect(Collectors.toList())
			} catch (_: Throwable) {
				flashError(getString(string.msg_no_modules))
				emptyList()
			}

		return createFindInProjectDialog(moduleDirs, manager.projectDir, mode)
	}

	protected open fun createFindInProjectDialog(
		moduleDirs: List<File>,
		projectRoot: File,
		mode: SearchMode,
	): AlertDialog? {
		val isReplace = mode == SearchMode.REPLACE
		val srcDirs = mutableListOf<File>()
		val binding = LayoutSearchProjectBinding.inflate(layoutInflater)
		binding.modulesContainer.removeAllViews()
		binding.replacement.isVisible = isReplace
		binding.matchCase.isChecked = isReplace
		binding.wholeWord.isChecked = false
		binding.projectFiles.isChecked = isReplace

		for (i in moduleDirs.indices) {
			val module = moduleDirs[i]
			val src = File(module, "src")

			if (!module.exists() || !module.isDirectory || !src.exists() || !src.isDirectory) {
				continue
			}

			val check = CheckBox(this)
			check.text = module.name
			check.isChecked = true

			val params = MarginLayoutParams(-2, -2)
			params.bottomMargin = dpToPx(4f)
			binding.modulesContainer.addView(check, params)
			srcDirs.add(src)
		}

		val builder = newMaterialDialogBuilder(this)
		builder.setTitle(if (isReplace) string.menu_replace_project else string.menu_find_project)
		builder.setView(binding.root)
		builder.setCancelable(false)
		builder.setPositiveButton(if (isReplace) string.btn_find_matches else string.menu_find) { dialog, _ ->
			val text =
				binding.input.editText!!
					.text
					.toString()
					.trim()
			if (text.isEmpty()) {
				flashError(string.msg_empty_search_query)
				return@setPositiveButton
			}

			val searchDirs = mutableListOf<File>()
			for (i in 0 until binding.modulesContainer.childCount) {
				val check = binding.modulesContainer.getChildAt(i) as CheckBox
				if (check.isChecked) {
					searchDirs.add(srcDirs[i])
				}
			}

			val extensions =
				binding.filter.editText!!
					.text
					.toString()
					.trim()
			val extensionList = mutableListOf<String>()
			if (extensions.isNotEmpty()) {
				if (extensions.contains("|")) {
					for (
					str in
					extensions
						.split(Pattern.quote("|").toRegex())
						.dropLastWhile { it.isEmpty() }
						.toTypedArray()
					) {
						val token = str.trim()
						if (token.isEmpty()) {
							continue
						}
						// Trim so a pipe-split token keeps no surrounding space; the file-name
						// suffix test is endsWith(), which a stray " kt" would never satisfy.
						extensionList.add(token)
					}
				} else {
					extensionList.add(extensions)
				}
			}

			if (binding.projectFiles.isChecked) {
				searchDirs.add(projectRoot)
			}

			if (searchDirs.isEmpty()) {
				flashError(string.msg_select_search_modules)
				return@setPositiveButton
			}

			val options =
				ProjectSearchOptions(
					matchCase = binding.matchCase.isChecked,
					wholeWord = binding.wholeWord.isChecked,
					bufferOverrides = openBufferSnapshots(),
					excludedDirNames =
						if (binding.projectFiles.isChecked) ProjectSearchOptions.PROJECT_ROOT_EXCLUDED_DIR_NAMES else emptySet(),
					nameExclusionRoot = if (binding.projectFiles.isChecked) projectRoot else null,
					excludedDirs = if (binding.projectFiles.isChecked) moduleDirs.map { File(it, "src") }.toSet() else emptySet(),
				)
			val replacement =
				binding.replacement.editText!!
					.text
					.toString()
			dialog.dismiss()
			discardReplaceUndo()

			getProgressSheet(string.msg_searching_project)?.apply {
				show(supportFragmentManager, "search_in_project_progress")
			}

			RecursiveFileSearcher.searchRecursiveAsync(
				text,
				extensionList,
				searchDirs,
				options,
			) { results ->
				if (isReplace) {
					onReplaceSearchResults(text, replacement, options, results)
					return@searchRecursiveAsync
				}
				val plugins = projectSearchPlugins()
				// When the built-in search finds nothing but a plugin may still match, keep
				// the progress indicator up until the plugin phase resolves.
				handleSearchResults(results, dismissProgress = plugins.isEmpty() || results.isNotEmpty())
				if (plugins.isNotEmpty()) {
					requestPluginSearchSections(plugins, text, extensionList, searchDirs, results)
				}
			}
		}

		builder.setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
		val dialog = builder.create()
		dialog.onLongPress(includeEditTexts = true) { view ->
			if (
				view is EditText
			) {
				view.selectCurrentWord()
				view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
				SearchFieldToolbar(view).show()
				true
			} else if (view === binding.input ||
				view === binding.filter ||
				view.parent === binding.input ||
				view.parent === binding.filter
			) {
				true
			} else {
				TooltipManager.showIdeCategoryTooltip(
					context = this,
					anchorView = binding.root,
					tag = TooltipTag.DIALOG_FIND_IN_PROJECT,
				)
				true
			}
		}

		if (isReplace) {
			mReplaceInProjectDialog = dialog
		} else {
			mFindInProjectDialog = dialog
		}
		return dialog
	}

	abstract fun getEditorForFile(file: File): CodeEditorView?

	protected fun openBufferSnapshots(): Map<File, String> =
		editorViewModel
			.getOpenedFiles()
			.mapNotNull { file ->
				getEditorForFile(file)
					?.editor
					?.text
					?.toString()
					?.let { file.absoluteFile to it }
			}.toMap()

	private fun onReplaceSearchResults(
		query: String,
		replacement: String,
		options: ProjectSearchOptions,
		results: Map<File, List<SearchResult>>,
	) {
		handleSearchResults(results)
		if (results.isNotEmpty()) {
			editorViewModel.startReplaceSession(ReplaceSession(query, replacement, options, results))
		}
	}

	override fun onReplaceRequested(session: ReplaceSession): Boolean {
		if (replaceCoordinator.isBusy) {
			flashError(string.msg_replace_busy)
			return false
		}
		editorViewModel.onSearchResultsReady(emptyMap())
		lifecycleScope.launch {
			val report = replaceCoordinator.replace(session)
			showReplaceReport(report, undone = false)
		}
		return true
	}

	private fun discardReplaceUndo() {
		replaceReportFlashbar?.dismiss()
		replaceReportFlashbar = null
		replaceCoordinator.discardUndo()
	}

	private fun showReplaceReport(
		report: ReplaceCoordinator.Report,
		undone: Boolean,
	) {
		val issues = report.skipped.size + report.failed.size
		val message =
			when {
				undone -> {
					getString(string.msg_replace_undone, report.changedFiles.size)
				}

				issues == 0 -> {
					getString(string.msg_replace_done, report.replacedMatches, report.changedFiles.size)
				}

				else -> {
					getString(
						string.msg_replace_done_with_issues,
						report.replacedMatches,
						report.changedFiles.size,
						report.skipped.size,
						report.failed.size,
					)
				}
			}
		val canUndo = !undone && replaceCoordinator.canUndo
		val builder = flashbarBuilder(duration = if (canUndo) DURATION_INDEFINITE else DURATION_LONG).message(message)
		if (canUndo) {
			builder
				.positiveActionText(string.undo)
				.positiveActionTapListener { bar ->
					if (replaceCoordinator.isBusy) {
						flashError(string.msg_replace_busy)
						return@positiveActionTapListener
					}
					bar.dismiss()
					replaceReportFlashbar = null
					lifecycleScope.launch {
						val undoReport = replaceCoordinator.undo()
						showReplaceReport(undoReport, undone = true)
					}
				}.negativeActionText(android.R.string.ok)
				.negativeActionTapListener { _ ->
					discardReplaceUndo()
				}
		}
		replaceReportFlashbar?.dismiss()
		replaceReportFlashbar = builder.build().also { it.showOnUiThread() }
		if (issues > 0) {
			showReplaceIssues(report)
		}
	}

	private fun showReplaceIssues(report: ReplaceCoordinator.Report) {
		val lines =
			report.skipped.map { (file, reason) ->
				val reasonText =
					when (reason) {
						SkipReason.CHANGED_SINCE_SEARCH -> string.reason_changed_since_search
						SkipReason.CHANGED_SINCE_REPLACE -> string.reason_changed_since_replace
						SkipReason.TAB_CLOSED -> string.reason_tab_closed
					}
				"${file.name}: ${getString(reasonText)}"
			} + report.failed.map { "${it.file.name}: ${it.message}" }
		newMaterialDialogBuilder(this)
			.setTitle(string.title_replace_report)
			.setMessage(lines.joinToString("\n"))
			.setPositiveButton(android.R.string.ok, null)
			.show()
	}

	enum class SearchMode { FIND, REPLACE }

	private fun projectSearchPlugins(): List<ProjectSearchExtension> =
		IDEApplication
			.getPluginManager()
			?.getAllPluginInstances()
			?.filterIsInstance<ProjectSearchExtension>()
			?: emptyList()

	private fun requestPluginSearchSections(
		plugins: List<ProjectSearchExtension>,
		query: String,
		extensions: List<String>,
		searchDirs: List<File>,
		exactResults: Map<File, List<SearchResult>>,
	) {
		val pluginManager = IDEApplication.getPluginManager() ?: return

		// handleSearchResults() just published the built-in results and bumped the generation;
		// capture it so a superseding search invalidates this fan-out's late results.
		val generation = editorViewModel.currentSearchGeneration
		val request =
			ProjectSearchRequest(
				query = query,
				roots = searchDirs,
				extensions = extensions,
			)
		// searchProject() is contractually called on the UI thread; launch the futures here.
		val futures =
			plugins.mapNotNull { plugin ->
				val pluginId =
					pluginManager.getPluginIdForInstance(plugin as org.appdevforall.codeonthego.plugins.IPlugin)
						?: plugin.javaClass.name
				try {
					plugin
						.searchProject(request)
						.exceptionally { error ->
							logger.warn("Project search plugin '{}' failed", pluginId, error)
							// Runs on whatever thread completed the future; recordPluginCrash may
							// force-disable the plugin, which mutates UI (tabs, sidebar).
							runOnUiThread { pluginManager.recordPluginCrash(pluginId) }
							emptyList()
						}
				} catch (error: Exception) {
					logger.warn("Project search plugin '{}' failed", pluginId, error)
					pluginManager.recordPluginCrash(pluginId)
					null
				}
			}
		if (futures.isEmpty()) {
			doDismissSearchProgress()
			return
		}

		// lifecycleScope cancels on destroy, so a slow plugin cannot pin this Activity/ViewModel
		// or post to a dead Activity; await() suspends instead of blocking a commonPool worker.
		lifecycleScope.launch {
			val pluginSections =
				withContext(Dispatchers.Default) {
					try {
						withTimeoutOrNull(TimeUnit.SECONDS.toMillis(PLUGIN_SEARCH_TIMEOUT_SECONDS)) {
							CompletableFuture.allOf(*futures.toTypedArray()).await()
						}
						futures
							// getNow() skips futures still pending after the timeout; orEmpty()
							// guards a Java plugin completing with a null list.
							.flatMap { future -> future.getNow(emptyList()).orEmpty() }
							// The nullable type is deliberate: the plugin API promises non-null
							// sections, but a Java plugin can still hand one back as null.
							.mapNotNull { section: ProjectSearchSection? -> section?.toSearchResultSection() }
					} catch (cancellation: CancellationException) {
						throw cancellation
					} catch (error: Exception) {
						logger.warn("Failed to collect project search plugin results", error)
						emptyList()
					}
				}
			val sections =
				buildList {
					if (exactResults.isNotEmpty()) {
						add(SearchResultSection(title = null, results = exactResults))
					}
					addAll(pluginSections)
				}
			editorViewModel.onSearchResultSectionsReady(generation, sections)
			doDismissSearchProgress()
		}
	}

	private fun ProjectSearchSection.toSearchResultSection(): SearchResultSection? {
		val grouped =
			results
				// mapNotNull guards a Java plugin returning null elements; a bare map() would
				// NPE in toSearchResult() and take down the whole fan-out. The nullable type is
				// deliberate: the API promises non-null elements, but Java code can violate that.
				.mapNotNull { result: ProjectSearchResult? -> result?.toSearchResult() }
				.groupBy { it.file }
		return grouped
			.takeIf { it.isNotEmpty() }
			?.let { SearchResultSection(title = title, results = it) }
	}

	private fun ProjectSearchResult.toSearchResult(): SearchResult {
		val range =
			Range(
				Position(startLine, startColumn),
				Position(endLine, endColumn),
			)
		return SearchResult(range, file, linePreview, matchText)
	}

	fun EditText.selectCurrentWord() {
		val content = text ?: return
		if (content.isEmpty()) return

		val currentStart = selectionStart
		val currentEnd = selectionEnd

		if (currentStart < 0 || currentEnd > content.length || currentStart != currentEnd) {
			return
		}

		val range = ICUUtils.getWordRange(content, currentStart, true)
		val newStart = IntPair.getFirst(range)
		val newEnd = IntPair.getSecond(range)

		val isValidRange =
			newStart >= 0 &&
				newEnd <= content.length &&
				newStart <= newEnd

		if (isValidRange && newStart != newEnd) {
			setSelection(newStart, newEnd)
		}
	}

	private fun initialSetup() {
		val manager = ProjectManagerImpl.getInstance()
		try {
			val project = manager.workspace?.rootProject
			if (project == null) {
				log.warn("GradleProject not initialized. Skipping initial setup...")
				return
			}

			var projectName = project.name
			if (projectName.isEmpty()) {
				projectName = manager.projectDir.name
			}

			supportActionBar!!.subtitle = projectName
		} catch (_: Throwable) {
			// ignored
		}
	}

	private fun openHelpActivity() {
		val intent = Intent(this, HelpActivity::class.java)
		intent.putExtra(CONTENT_KEY, getString(string.docs_url))
		startActivity(intent)
	}

	private fun attachLanguageClient() {
		val activity = this as EditorHandlerActivity
		if (IDELanguageClientImpl.isInitialized()) {
			IDELanguageClientImpl.getInstance().setActivity(activity)
		} else {
			IDELanguageClientImpl.initialize(activity)
		}

		connectClient(IDELanguageClientImpl.getInstance())
	}

	private suspend fun initLspClient() {
		attachLanguageClient()

		val results =
			try {
				connectDebugClient(debuggerViewModel.debugClient).values
			} catch (e: Exception) {
				if (e is CancellationException) {
					throw e
				}

				Sentry.captureException(e)
				logger.error("Unable to connect LSP servers with debug client", e)
				listOf(DebugClientConnectionResult.Failure(cause = e))
			}

		if (results.any { it is DebugClientConnectionResult.Failure }) {
			// one or more debug adapters failed to initialize
			val message =
				buildString {
					results.filterIsInstance<DebugClientConnectionResult.Failure>().forEach { result ->
						val msg =
							result.contextRes?.let(::getString)
								?: result.context
								?: (result.cause as? SocketException?).let { err ->
									val msg = err?.message ?: ""
									when {
										msg.contains("EPERM") -> {
											getString(string.debugger_error_errno_eperm, getString(string.app_name))
										}

										msg.contains("ECONNREFUSED") -> {
											getString(string.debugger_error_errno_econnrefused, getString(string.app_name))
										}

										else -> {
											null
										}
									}
								}
								?: (result.cause as? ErrnoException? ?: result.cause?.cause as? ErrnoException?)?.let { err ->
									when (err.errno) {
										OsConstants.EPERM -> {
											getString(string.debugger_error_errno_eperm, getString(string.app_name))
										}

										OsConstants.ECONNREFUSED -> {
											getString(string.debugger_error_errno_econnrefused, getString(string.app_name))
										}

										else -> {
											getString(R.string.debugger_error_errno, err.errno)
										}
									}
								}
								?: getString(R.string.debugger_error_debugger_startup_failure, getString(R.string.app_name))

						append(msg)
						append(System.lineSeparator())
					}

					if (isNotBlank()) {
						append(System.lineSeparator())
					}

					append(getString(R.string.debugger_error_suggestion_network_restriction, getString(R.string.app_name)))
				}

			withContext(Dispatchers.Main) {
				newMaterialDialogBuilder(this@ProjectHandlerActivity)
					.setTitle(R.string.debugger_error_network_access_error)
					.setMessage(message)
					.setPositiveButton(android.R.string.ok, null)
					.show()
			}
		}
	}

	open fun getProgressSheet(msg: Int): ProgressSheet? {
		doDismissSearchProgress()

		mSearchingProgress =
			ProgressSheet().also {
				it.isCancelable = false
				it.setMessage(getString(msg))
				it.setSubMessageEnabled(false)
			}

		return mSearchingProgress
	}
}
