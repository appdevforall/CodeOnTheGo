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

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.LeadingMarginSpan
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver.OnGlobalLayoutListener
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.annotation.GravityInt
import androidx.annotation.RequiresApi
import androidx.annotation.UiThread
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.Insets
import androidx.core.os.BundleCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_COLLAPSED
import com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_HIDDEN
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayout.Tab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.FeedbackButtonManager
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.R.string
import org.appdevforall.codeonthego.actions.build.DebugAction
import org.appdevforall.codeonthego.activities.MainActivity
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.adapters.DiagnosticsAdapter
import org.appdevforall.codeonthego.adapters.SearchListAdapter
import org.appdevforall.codeonthego.api.BuildOutputProvider
import org.appdevforall.codeonthego.api.LogsProvider
import org.appdevforall.codeonthego.app.EdgeToEdgeIDEActivity
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.databinding.LayoutDiagnosticInfoBinding
import org.appdevforall.codeonthego.deeplink.ConsumedRequests
import org.appdevforall.codeonthego.events.InstallationEvent
import org.appdevforall.codeonthego.fragments.debug.DebuggerFragment
import org.appdevforall.codeonthego.fragments.output.ShareableOutputFragment
import org.appdevforall.codeonthego.fragments.sidebar.FileTreeFragment
import org.appdevforall.codeonthego.handlers.EditorActivityLifecyclerObserver
import org.appdevforall.codeonthego.handlers.LspHandler.registerLanguageServers
import org.appdevforall.codeonthego.handlers.SnippetHandler.loadPluginSnippets
import org.appdevforall.codeonthego.handlers.SnippetHandler.loadUserSnippets
import org.appdevforall.codeonthego.handlers.SnippetHandler.refreshPluginSnippets
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.indexing.service.IndexingState
import org.appdevforall.codeonthego.interfaces.DiagnosticClickListener
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.models.DiagnosticItem
import org.appdevforall.codeonthego.models.DeepLinkRequest
import org.appdevforall.codeonthego.models.DiagnosticGroup
import org.appdevforall.codeonthego.models.EditorIntentExtras
import org.appdevforall.codeonthego.models.OpenedFile
import org.appdevforall.codeonthego.models.PendingFileRequest
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.models.SearchResult
import org.appdevforall.codeonthego.plugins.extensions.FileTabMenuItem
import org.appdevforall.codeonthego.plugins.manager.ui.PluginEditorTabManager
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.services.debug.DebuggerService
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.appdevforall.codeonthego.tasks.mainThreadHandler
import org.appdevforall.codeonthego.ui.CodeEditorView
import org.appdevforall.codeonthego.ui.ContentTranslatingDrawerLayout
import org.appdevforall.codeonthego.ui.MetricsCarouselController
import org.appdevforall.codeonthego.ui.SwipeRevealLayout
import org.appdevforall.codeonthego.uidesigner.UIDesignerActivity
import org.appdevforall.codeonthego.utils.ActionMenuUtils.showPopupWindow
import org.appdevforall.codeonthego.utils.DialogUtils.newMaterialDialogBuilder
import org.appdevforall.codeonthego.utils.FileUtils
import org.appdevforall.codeonthego.utils.FlashType
import org.appdevforall.codeonthego.utils.InstallationResultHandler
import org.appdevforall.codeonthego.utils.InstallationResultHandler.onResult
import org.appdevforall.codeonthego.utils.IntentUtils
import org.appdevforall.codeonthego.utils.MemoryUsageWatcher
import org.appdevforall.codeonthego.utils.MetricsAnnotationStore
import org.appdevforall.codeonthego.utils.MetricsCsv
import org.appdevforall.codeonthego.utils.MetricsCsvFile
import org.appdevforall.codeonthego.utils.MetricsSnapshotAssembler
import org.appdevforall.codeonthego.utils.StringsInjectionException
import org.appdevforall.codeonthego.utils.StringsXmlInjector
import org.appdevforall.codeonthego.utils.applyBottomSheetAnchorForOrientation
import org.appdevforall.codeonthego.utils.applyImmersiveModeInsets
import org.appdevforall.codeonthego.utils.applyResponsiveAppBarInsets
import org.appdevforall.codeonthego.utils.applyRootSystemInsetsAsPadding
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashMessage
import org.appdevforall.codeonthego.utils.getOrStoreInitialPadding
import org.appdevforall.codeonthego.utils.getStringWithAppName
import org.appdevforall.codeonthego.utils.isAtLeastR
import org.appdevforall.codeonthego.utils.isDeepLinkTargetOfOpenProject
import org.appdevforall.codeonthego.viewmodel.ApkInstallationViewModel
import org.appdevforall.codeonthego.viewmodel.AppLogsCoordinator
import org.appdevforall.codeonthego.viewmodel.AppLogsViewModel
import org.appdevforall.codeonthego.viewmodel.BottomSheetViewModel
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.appdevforall.codeonthego.viewmodel.EditorViewModel
import org.appdevforall.codeonthego.viewmodel.FileManagerViewModel
import org.appdevforall.codeonthego.viewmodel.FileOpResult
import org.appdevforall.codeonthego.viewmodel.IDELogsViewModel
import org.appdevforall.codeonthego.viewmodel.IndexingStatusFormatter
import org.appdevforall.codeonthego.viewmodel.MetricsViewModel
import org.appdevforall.codeonthego.viewmodel.RecentProjectsViewModel
import org.appdevforall.codeonthego.viewmodel.WADBConnectionViewModel
import org.appdevforall.codeonthego.xml.resources.ResourceTableRegistry
import org.appdevforall.codeonthego.xml.versions.ApiVersionsRegistry
import org.appdevforall.codeonthego.xml.widgets.WidgetTableRegistry
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode.MAIN
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import rikka.shizuku.Shizuku
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Base class for EditorActivity which handles most of the view related things.
 *
 * @author Akash Yadav
 */
@Suppress("MemberVisibilityCanBePrivate")
abstract class BaseEditorActivity :
	EdgeToEdgeIDEActivity(),
	TabLayout.OnTabSelectedListener,
	DiagnosticClickListener {
	protected var mLifecycleObserver: EditorActivityLifecyclerObserver? = null
	protected var diagnosticInfoBinding: LayoutDiagnosticInfoBinding? = null
	protected var filesTreeFragment: FileTreeFragment? = null
	protected var editorBottomSheet: BottomSheetBehavior<out View?>? = null
	private var drawerToggle: ActionBarDrawerToggle? = null
	private var bottomSheetCallback: BottomSheetBehavior.BottomSheetCallback? = null
	private val metricsViewModel by viewModels<MetricsViewModel>()

	/**
	 * Sample history lives in [MetricsViewModel] so it survives configuration changes and activity
	 * recreation rather than depending on this activity's configChanges declaration (ADFA-5486).
	 */
	protected val memoryUsageWatcher get() = metricsViewModel.memoryUsageWatcher

	protected val networkUsageWatcher get() = metricsViewModel.networkUsageWatcher

	protected val powerUsageWatcher get() = metricsViewModel.powerUsageWatcher

	protected val metricsCarousel by lazy {
		MetricsCarouselController(
			memoryUsageWatcher = memoryUsageWatcher,
			networkUsageWatcher = networkUsageWatcher,
			powerUsageWatcher = powerUsageWatcher,
			lineColorFor = Companion::getMemUsageLineColorFor,
			annotations = metricsViewModel.annotations,
		)
	}

	/**
	 * The metrics file to attach to feedback, or `null` when there is nothing to say (ADFA-5534).
	 *
	 * A report of "it got slow" arrives with no way to correlate it against anything; the session's
	 * own samples turn that into something diagnosable.
	 *
	 * Assembled and written off the main thread: MetricsSnapshotAssembler is @AnyThread and takes
	 * each watcher's own history lock, and the file is up to a megabyte and gzipped on the way out.
	 * Returns null when nothing has been sampled, so feedback sent from a freshly started IDE
	 * carries no empty attachment -- the writer would happily produce a header-only file, and
	 * sending one is the caller's decision, not its.
	 */
	private suspend fun metricsAttachmentForFeedback(): File? {
		// Off the main thread. MetricsSnapshotAssembler is @AnyThread precisely because a crash
		// arrives on whatever thread threw -- every read inside takes the watcher's own history
		// lock. Forcing it onto the UI thread allocated eleven LongArray(3600) and copied 39,600
		// longs there, while contending for three locks the samplers hold.
		val snapshot =
			withContext(Dispatchers.IO) {
				MetricsSnapshotAssembler.assemble(
					context = this@BaseEditorActivity,
					memory = memoryUsageWatcher,
					network = networkUsageWatcher,
					power = powerUsageWatcher,
					annotations = metricsViewModel.annotations,
				)
			}
		if (!snapshot.hasRows) {
			return null
		}
		return withContext(Dispatchers.IO) {
			MetricsCsvFile.writeForReport(applicationContext, snapshot)
		}
	}

	/** Records a significant event for the charts to annotate (ADFA-5486). */
	fun recordMetricsAnnotation(label: String) {
		metricsViewModel.annotations.record(label)
	}

	/**
	 * Marks a build outcome on the charts (ADFA-5509).
	 *
	 * Separate from [recordMetricsAnnotation] so a build outcome cannot be recorded as an ordinary
	 * task marker, which the throttle is allowed to drop -- and so a task name cannot be recorded
	 * as an outcome, which would give it an unthrottled marker in the error colour.
	 */
	fun recordBuildAnnotation(kind: MetricsAnnotationStore.Kind) {
		metricsViewModel.annotations.recordBuild(kind)
	}

	private val fileManagerViewModel by viewModels<FileManagerViewModel>()
	private var feedbackButtonManager: FeedbackButtonManager? = null
	private var fullscreenManager: FullscreenManager? = null
	private val topEdgeThreshold by lazy { dpToPx(TOP_EDGE_SWIPE_THRESHOLD_DP) }

	var isDestroying = false
		protected set

	/**
	 * Whether the metrics samplers have been started this session. See
	 * [startMetricsSamplingIfNeeded]; nothing samples until the carousel is first shown.
	 */
	private var metricsSamplingStarted = false

	/**
	 * Editor activity's [CoroutineScope] for executing tasks in the background.
	 */
	protected val editorActivityScope = CoroutineScope(Dispatchers.Default)

	var uiDesignerResultLauncher: ActivityResultLauncher<Intent>? = null
	val editorViewModel by viewModels<EditorViewModel>()

	val recentProjectsViewModel by viewModels<RecentProjectsViewModel>()
	val debuggerViewModel by viewModels<DebuggerViewModel>()
	val bottomSheetViewModel by viewModels<BottomSheetViewModel>()
	val apkInstallationViewModel by viewModels<ApkInstallationViewModel>()
	val wadbConnectionViewModel by viewModels<WADBConnectionViewModel>()

	val appLogsViewModel by viewModels<AppLogsViewModel>()

	// Same ViewModelStore key as IDELogFragment's activityViewModels(), so both see one instance.
	private val ideLogsViewModel by viewModels<IDELogsViewModel>()
	var appLogsCoordinator: AppLogsCoordinator? = null

	// Mirrors EditorHandlerActivity's/ProjectHandlerActivity's own same-named, independently-tracked
	// flags: set only once onCreate reaches its end without bailing out early (the "no matching
	// project" doomed-duplicate-instance branch above returns before this runs). preDestroy() checks
	// it before touching the process-wide singletons this onCreate registers this instance with
	// (BuildOutputProvider, LogsProvider, the plugin snippet-refresh listener) -- a doomed instance
	// never actually registered as their owner, so clearing them on its teardown would wipe out
	// whatever a genuinely live sibling instance set up instead.
	private var didCompleteLiveOnCreate = false

	// The editor-side counterpart of MainActivity.consumedDeepLinkRequests, for the two deep-link
	// extras this activity consumes from its intent (DeepLinkRequest in onCreate/onNewIntent,
	// PendingFileRequest in postProjectInit): intent.removeExtra only mutates this process's Intent
	// object, so after process death the system re-creates this activity from the *parceled* intent
	// with the extras still on it, and the drained request would fire again with no user action --
	// yanking the editor back to a file/line the user navigated away from before the kill. Persisted
	// via onSaveInstanceState (restored at the top of onCreate) so consumption survives exactly the
	// recreate paths removeExtra cannot cover.
	protected val consumedDeepLinkRequests = ConsumedRequests<DeepLinkRequest>()
	protected val consumedFileRequests = ConsumedRequests<PendingFileRequest>()

	/**
	 * Arms [request] on [target] for [postProjectInit]'s deferred read, un-marking it as consumed
	 * first: a deliberately re-armed request (e.g. the same file/line navigation requested a second
	 * time, parked mid-sync) must not be skipped by the consumed-check just because an equal-by-value
	 * request was applied earlier. Every putExtra of this key onto a live activity's own intent goes
	 * through here so arming and the consumed bookkeeping cannot drift apart.
	 */
	protected fun armPendingFileRequest(
		target: Intent,
		request: PendingFileRequest,
	) {
		consumedFileRequests.remove(request)
		target.putExtra(PendingFileRequest.EXTRA_KEY, request)
	}

	/**
	 * Removes the pending file request from this activity's intent and records it as consumed (see
	 * [consumedFileRequests] for why removal alone is not durable). Returns the request when it was
	 * still pending, or `null` when there was none or it had already been consumed -- i.e. the intent
	 * carrying it is a post-process-death redelivery, not a new navigation.
	 */
	protected fun drainPendingFileRequest(): PendingFileRequest? {
		val request =
			IntentCompat.getParcelableExtra(intent, PendingFileRequest.EXTRA_KEY, PendingFileRequest::class.java)
				?: return null
		val alreadyConsumed = request in consumedFileRequests
		consumedFileRequests.add(request)
		intent.removeExtra(PendingFileRequest.EXTRA_KEY)
		return request.takeUnless { alreadyConsumed }
	}

	@Suppress("ktlint:standard:backing-property-naming")
	internal var _binding: ActivityEditorBinding? = null
	val binding: ActivityEditorBinding
		get() =
			_binding
				?: throw IllegalStateException("Activity destroyed; binding not accessible")
	val content: ContentEditorBinding
		get() = binding.content

	override val subscribeToEvents: Boolean
		get() = true

	protected val contentOrNull: ContentEditorBinding?
		get() {
			if (_binding == null || isDestroyed || isDestroying) {
				return null
			}
			return _binding!!.content
		}

	private val onBackPressedCallback: OnBackPressedCallback =
		object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				when {
					binding.editorDrawerLayout.isDrawerOpen(GravityCompat.START) -> {
						binding.editorDrawerLayout.closeDrawer(GravityCompat.START)
					}

					bottomSheetViewModel.sheetBehaviorState != STATE_COLLAPSED -> {
						bottomSheetViewModel.setSheetState(sheetState = STATE_COLLAPSED)
					}

					binding.swipeReveal.isOpen -> {
						binding.swipeReveal.close()
					}

					else -> {
						doConfirmProjectClose()
					}
				}
			}
		}

	private val shizukuBinderReceivedListener =
		Shizuku.OnBinderReceivedListener {
			invalidateOptionsMenu()
		}

	private var isImeVisible = false
	private var contentCardRealHeight: Int? = null
	private var isDebuggerStarting = false
		@UiThread set(value) {
			field = value
			onUpdateProgressBarVisibility()
			postIndexingStatusUpdate()
		}

	private var debuggerService: DebuggerService? = null
	private var debuggerPostConnectionAction: (suspend () -> Unit)? = null
	private val debuggerServiceConnection =
		object : ServiceConnection {
			override fun onServiceConnected(
				name: ComponentName,
				service: IBinder,
			) {
				debuggerService = (service as DebuggerService.Binder).getService()
				debuggerService!!.targetPackage = debuggerViewModel.debugeePackageFlow.value
				// Also passes on a VM that attached before the bind (a recreated editor).
				debuggerService!!.onConnectionStateUpdated(debuggerViewModel.connectionState.value)

				isDebuggerStarting = false
				// Taken once: a later rebind (the app attached after the idle unbind) must not launch again.
				val action = debuggerPostConnectionAction
				debuggerPostConnectionAction = null
				activityScope.launch(Dispatchers.Main.immediate) {
					doSetStatus(getString(string.debugger_started))
					action?.invoke()
				}
			}

			override fun onServiceDisconnected(name: ComponentName?) {
				debuggerService = null
				isDebuggerStarting = false
			}
		}

	private val debuggerServiceStopHandler = Handler(Looper.getMainLooper())
	private val debuggerServiceStopRunnable =
		Runnable {
			if (debuggerService != null && debuggerViewModel.connectionState.value < DebuggerConnectionState.ATTACHED) {
				unbindDebuggerService()
			}
		}

	private fun unbindDebuggerService() {
		try {
			unbindService(debuggerServiceConnection)
		} catch (e: Throwable) {
			if (e !is IllegalArgumentException) {
				log.error("Failed to stop debugger service", e)
			}
		} finally {
			debuggerService = null
		}
	}

	private fun startDebuggerAndDo(action: suspend () -> Unit) {
		activityScope.launch(Dispatchers.Main.immediate) {
			if (debuggerService != null) {
				action()
			} else {
				debuggerPostConnectionAction = action
				ensureDebuggerServiceBound()
			}
		}
	}

	fun ensureDebuggerServiceBound() {
		if (debuggerService != null) return

		if (isDebuggerStarting) {
			log.info("Debugger service is already starting, ignoring...")
			return
		}

		isDebuggerStarting = true

		val intent =
			Intent(this, DebuggerService::class.java)
				.apply {
					val currentOrDefaultDisplay =
						ContextCompat.getDisplayOrDefault(this@BaseEditorActivity)
					putExtra(DebuggerService.EXTRA_DISPLAY_ID, currentOrDefaultDisplay.displayId)
				}

		if (bindService(intent, debuggerServiceConnection, BIND_AUTO_CREATE)) {
			postStopDebuggerServiceIfNotConnected()
			doSetStatus(getString(string.debugger_starting))
		} else {
			isDebuggerStarting = false
			log.error("Debugger service doesn't exist or the IDE is not allowed to access it.")
			doSetStatus(getString(string.debugger_starting_failed))
		}
	}

	private fun postStopDebuggerServiceIfNotConnected() {
		debuggerServiceStopHandler.removeCallbacks(debuggerServiceStopRunnable)
		debuggerServiceStopHandler.postDelayed(
			debuggerServiceStopRunnable,
			DEBUGGER_SERVICE_STOP_DELAY_MS,
		)
	}

	protected var optionsMenuInvalidator: Runnable? = null

	// Collapses the bottom sheet after its initial onboarding "peek" on first launch.
	private val bottomSheetOnboardingCollapseRunnable =
		Runnable {
			bottomSheetViewModel.setSheetState(STATE_COLLAPSED)
			app.prefManager.putBoolean(KEY_BOTTOM_SHEET_SHOWN, true)
		}

	private var gestureDetector: GestureDetector? = null
	private val flingDistanceThreshold by lazy { dpToPx(100f) }
	private val flingVelocityThreshold by lazy { dpToPx(100f) }

	private var editorAppBarInsetTop: Int = 0

	companion object {
		const val DEBUGGER_SERVICE_STOP_DELAY_MS: Long = 60 * 1000

		/**
		 * The plot colour for a watched process.
		 *
		 * Lives on the companion, not on the activity: a bound reference to an activity method is
		 * handed to [MetricsCarouselController], which is in turn handed to the floating window and
		 * outlives an activity recreation. A pure function of the process name has no business
		 * pinning an activity in memory, and this one is exactly that.
		 *
		 * An unrecognised name falls back rather than throwing. This is reached from the
		 * once-a-second sample listener and from RecyclerView's bind pass, so a name nobody added a
		 * colour for would take the editor down from a timer callback or mid-layout -- a crash for
		 * the sake of a line colour. 5d00a796a and 4c65554e5 each established that; this branch
		 * removed it again, so it is written down here rather than rediscovered a fourth time.
		 */
		@JvmStatic
		fun getMemUsageLineColorFor(proc: MemoryUsageWatcher.ProcessMemoryInfo): Int =
			when (proc.pname) {
				PROC_IDE -> Color.BLUE
				PROC_GRADLE_TOOLING -> Color.RED
				PROC_GRADLE_DAEMON -> Color.GREEN
				else -> Color.GRAY
			}

		// Aliases, not copies. The names belong to the CSV, whose header is a published contract;
		// see MetricsCsv.PROC_IDE for why they live there. Kept as protected members because
		// subclasses use them.
		protected val PROC_IDE = MetricsCsv.PROC_IDE

		@JvmStatic
		protected val PROC_GRADLE_TOOLING = MetricsCsv.PROC_GRADLE_TOOLING

		@JvmStatic
		protected val PROC_GRADLE_DAEMON = MetricsCsv.PROC_GRADLE_DAEMON

		@JvmStatic
		protected val log: Logger = LoggerFactory.getLogger(BaseEditorActivity::class.java)

		private const val OPTIONS_MENU_INVALIDATION_DELAY = 150L
		private const val TOP_EDGE_SWIPE_THRESHOLD_DP = 60f

		const val EDITOR_CONTAINER_SCALE_FACTOR = 0.87f
		const val KEY_BOTTOM_SHEET_SHOWN = "editor_bottomSheetShown"
		const val KEY_PROJECT_PATH = "saved_projectPath"
		private const val KEY_CONSUMED_DEEP_LINK_REQUESTS = "saved_consumedDeepLinkRequests"
		private const val KEY_CONSUMED_FILE_REQUESTS = "saved_consumedFileRequests"
	}

	protected abstract fun provideCurrentEditor(): CodeEditorView?

	protected abstract fun provideEditorAt(index: Int): CodeEditorView?

	internal abstract fun doOpenFile(
		file: File,
		selection: Range?,
	)

	protected abstract fun doDismissSearchProgress()

	protected abstract fun getOpenedFiles(): List<OpenedFile>

	internal abstract fun doConfirmProjectClose()

	internal abstract fun doOpenHelp()

	protected open fun preDestroy() {
		if (didCompleteLiveOnCreate) {
			BuildOutputProvider.clearBottomSheet()
			// A rotation keeps both view models and re-attaches them in the new onCreate; detaching
			// here would leave plugin reads empty in between.
			if (!isChangingConfigurations) LogsProvider.detach(appLogsViewModel, ideLogsViewModel)

			IDEApplication.getPluginManager()?.setSnippetRefreshListener(null)
		}

		Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
		if (isAtLeastR()) wadbConnectionViewModel.stop(this)

		appLogsCoordinator?.also(lifecycle::removeObserver)
		appLogsCoordinator = null

		drawerToggle?.let { binding.editorDrawerLayout.removeDrawerListener(it) }
		drawerToggle = null
		bottomSheetCallback?.let { editorBottomSheet?.removeBottomSheetCallback(it) }
		bottomSheetCallback = null

		runCatching { onBackPressedCallback.remove() }
		runCatching { debuggerServiceStopHandler.removeCallbacks(debuggerServiceStopRunnable) }
		optionsMenuInvalidator?.also { mainThreadHandler.removeCallbacks(it) }
		optionsMenuInvalidator = null
		mainThreadHandler.removeCallbacks(bottomSheetOnboardingCollapseRunnable)

		apkInstallationViewModel.destroy(this)

		feedbackButtonManager = null
		mLifecycleObserver?.let {
			runCatching { lifecycle.removeObserver(it) }
		}
		mLifecycleObserver = null

		diagnosticInfoBinding = null
		filesTreeFragment = null
		editorBottomSheet = null
		gestureDetector = null

		fullscreenManager?.destroy()
		fullscreenManager = null

		// Same reasoning as onPause: a floating carousel is bound to the window, not to these
		// views. On a real teardown the window goes with the editor, so releasing the controller
		// then is correct -- but the window has to be told, first. Closing the controller under a
		// window that is still on screen left frozen charts and dead camera and CSV buttons, with
		// nothing saying the data source had gone; the watchers stop with MetricsViewModel anyway,
		// so there is no version of this where the floating carousel outlives the editor usefully.
		if (isDestroying) {
			closeFloatingMetricsCarousel()
		}
		if (!isMetricsCarouselUndocked() || isDestroying) {
			metricsCarousel.unbind()
		}
		if (isDestroying) {
			metricsCarousel.close()
		}
		_binding = null

		if (isDestroying) {
			// Sampling itself is stopped by MetricsViewModel.onCleared; the history has to outlive a
			// recreation, so it must not be torn down whenever this activity goes away.
			memoryUsageWatcher.listener = null
			networkUsageWatcher.listener = null
			// The third one too. It was missed when the power page was added, and only
			// metricsCarousel.unbind() a few lines above was releasing it -- under an identity
			// check, and skipped entirely for an undocked carousel. Asymmetry here is what hides
			// which watcher is holding a dead controller.
			powerUsageWatcher.listener = null
			editorActivityScope.cancelIfActive("Activity is being destroyed")
		}

		// On every destroy, not only a finish: Android does not release a binding of an AppCompat
		// activity, so the overlay would stay up with buttons that reach no editor (ADFA-7758). A
		// recreated editor binds again when it learns that an app is attached.
		unbindDebuggerService()
	}

	protected open fun postDestroy() {
		// didCompleteLiveOnCreate as well as isDestroying, for the same reason preDestroy above and
		// both of ProjectHandlerActivity's teardown hooks carry it -- and it matters more here, because
		// everything below is process-wide rather than per-instance. An instance whose onCreate took the
		// deep-link `deepLinkTargetsAnotherProject` bail (finish() + return) never registered any of
		// this, but it *is* finishing, so isDestroying alone let it unregister the Lookup and clear all
		// three registries out from under the live sibling that did register them.
		if (didCompleteLiveOnCreate && isDestroying) {
			Lookup.getDefault().unregisterAll()
			ApiVersionsRegistry.getInstance().clear()
			ResourceTableRegistry.getInstance().clear()
			WidgetTableRegistry.getInstance().clear()
		}
	}

	override fun bindLayout(): View {
		this._binding = ActivityEditorBinding.inflate(layoutInflater)
		this.diagnosticInfoBinding = this.content.diagnosticInfo
		return this.binding.root
	}

	override fun onApplyWindowInsets(insets: WindowInsetsCompat) {
		super.onApplyWindowInsets(insets)

		val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
		val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())

		applyStandardInsets(systemBars)

		applyImmersiveModeInsets(systemBars)

		handleKeyboardInsets(imeInsets, systemBars)
	}

	private fun applyStandardInsets(systemBars: Insets) {
		val root = _binding?.root ?: return
		val initial = root.getOrStoreInitialPadding()
		root.updatePadding(bottom = initial.bottom + systemBars.bottom)
	}

	private fun applyImmersiveModeInsets(systemBars: Insets) {
		_binding?.content?.applyImmersiveModeInsets(systemBars)
	}

	private fun handleKeyboardInsets(
		imeInsets: Insets,
		systemBars: Insets,
	) {
		val isImeVisible = imeInsets.bottom > 0
		_binding?.content?.bottomSheet?.setImeVisible(isImeVisible)

		_binding?.contentCard?.apply {
			when {
				isImeVisible -> {
					contentCardRealHeight?.let { baseHeight ->
						updateLayoutParams<ViewGroup.LayoutParams> {
							val diff = (imeInsets.bottom - systemBars.bottom).coerceAtLeast(0)
							height = (baseHeight - diff).coerceAtLeast(0)
						}
					}
				}

				else -> {
					updateLayoutParams<ViewGroup.LayoutParams> {
						height = ViewGroup.LayoutParams.MATCH_PARENT
					}
					post { contentCardRealHeight = measuredHeight }
				}
			}
		}

		if (this.isImeVisible != isImeVisible) {
			this.isImeVisible = isImeVisible

			if (editorViewModel.isFullscreen) {
				// Hide the bottom sheet if in fullscreen mode, but only collapse it if keyboard
				// is open so the symbol input view is visible
				val targetState = if (isImeVisible) STATE_COLLAPSED else STATE_HIDDEN
				editorBottomSheet?.state = targetState
			}

			onSoftInputChanged()
		}
	}

	override fun onApplySystemBarInsets(insets: Insets) {
		super.onApplySystemBarInsets(insets)
		editorAppBarInsetTop = insets.top
	}

	@Subscribe(threadMode = MAIN)
	open fun onInstallationResult(event: InstallationEvent.InstallationResultEvent) {
		val intent = event.intent
		if (isDestroying) {
			return
		}

		val packageName = onResult(this, intent)
		if (packageName == null) {
			InstallationResultHandler.conflictPackage(intent)?.let { conflictingPackage ->
				showInstallConflictDialog(conflictingPackage)
			}
			return
		}
		val isDebugging = event.intent.getBooleanExtra(DebugAction.ID, false)
		if (!isDebugging) {
			doLaunchApp(packageName)
			return
		}

		debuggerViewModel.debugeePackage = packageName
		startDebuggerAndDo {
			withContext(Dispatchers.Main.immediate) {
				doLaunchApp(
					packageName = packageName,
					debug = true,
				)
			}
		}
	}

	private fun doLaunchApp(
		packageName: String,
		debug: Boolean = false,
	) {
		// A debug launch waits on the Debug app card while Settings is in front, and a theme or locale
		// change there recreates this activity: the app scope outlives it, and must not hold it.
		val scope = if (debug) IDEApplication.instance.coroutineScope else activityScope
		val context = if (debug) applicationContext else this
		val performLaunch = {
			debuggerViewModel.debugeePackage = packageName
			scope.launch(Dispatchers.Main.immediate) {
				IntentUtils.launchApp(
					context = context,
					packageName = packageName,
					debug = debug,
				)
			}
		}

		if (BuildPreferences.launchAppAfterInstall) {
			performLaunch()
			return
		}

		val builder = newMaterialDialogBuilder(this)
		builder.setTitle(string.msg_action_open_title_application)
		builder.setMessage(string.msg_action_open_application)
		builder.setPositiveButton(string.yes) { dialog, _ ->
			dialog.dismiss()
			performLaunch()
		}
		builder.setNegativeButton(string.no, null)
		builder.show()
	}

	private fun showInstallConflictDialog(packageName: String) {
		val builder = newMaterialDialogBuilder(this)
		builder.setTitle(string.msg_install_conflict_title)
		builder.setMessage(getString(string.msg_install_conflict_message, packageName, getString(string.app_name)))
		builder.setPositiveButton(string.action_uninstall) { dialog, _ ->
			dialog.dismiss()
			startActivity(InstallationResultHandler.createUninstallIntent(packageName))
		}
		builder.setNegativeButton(android.R.string.cancel, null)
		builder.show()
	}

	/**
	 * Restores the project path on recreation (saved state, launch intent, or last opened
	 * project) and routes back to MainActivity if none is available, rather than crashing while
	 * building the editor UI.
	 */
	override fun onCreate(savedInstanceState: Bundle?) {
		// Restored before the deep-link reads below: a savedInstanceState means this is a recreate
		// (config change or post-process-death), and post-process-death the intent read next still
		// carries every extra this task already consumed -- see consumedDeepLinkRequests' docs.
		consumedDeepLinkRequests.restore(
			savedInstanceState?.let {
				BundleCompat.getParcelableArrayList(it, KEY_CONSUMED_DEEP_LINK_REQUESTS, DeepLinkRequest::class.java)
			},
		)
		consumedFileRequests.restore(
			savedInstanceState?.let {
				BundleCompat.getParcelableArrayList(it, KEY_CONSUMED_FILE_REQUESTS, PendingFileRequest::class.java)
			},
		)

		// DeepLinkActivity routes a deep link to this activity's class only when it believes a live
		// singleTask instance already exists to handle it via onNewIntent (see
		// ActionContextProvider.getLiveActivity()'s docs on how that check can still be stale) -- if
		// Android instead spins up a genuinely new instance, this onCreate runs and onNewIntent
		// never does, so this is EXTRA_KEY's only other reader on the editor side. An
		// already-consumed request is treated as absent: it can only be here again because a
		// post-process-death recreate redelivered the parceled intent verbatim, and acting on it
		// again would bounce the user back into a project switch they already performed (or
		// abandoned) before the kill.
		val deepLinkRequest =
			IntentCompat
				.getParcelableExtra(intent, DeepLinkRequest.EXTRA_KEY, DeepLinkRequest::class.java)
				?.takeUnless { it in consumedDeepLinkRequests }

		// The OS can recreate EditorActivity after process death without routing through
		// MainActivity, leaving the ProjectManagerImpl singleton's lateinit projectPath unset.
		// Restore it from the saved state or the launch intent; only fall back to the last opened
		// project when there's no pending deep link -- otherwise this would silently open the wrong
		// project instead of the one the link actually requested.
		val explicitProjectPath =
			savedInstanceState?.getString(KEY_PROJECT_PATH)?.takeIf { it.isNotBlank() }
				?: intent?.getStringExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)?.takeIf { it.isNotBlank() }
		val restoredProjectPath =
			explicitProjectPath
				?: if (deepLinkRequest == null) {
					GeneralPreferences.lastOpenedProject
						.takeIf { it.isNotBlank() && it != GeneralPreferences.NO_OPENED_PROJECT }
				} else {
					null
				}
		if (restoredProjectPath != null) {
			ProjectManagerImpl.getInstance().projectPath = restoredProjectPath
		}
		super.onCreate(savedInstanceState)

		// If we still have no project path after every fallback, we cannot safely build the
		// editor UI (setupToolbar -> getProjectName dereferences the project path). Route the
		// user back to MainActivity instead of crashing -- forwarding a pending deep link along so
		// MainActivity can still resolve and open the requested project, instead of silently
		// dropping it here.
		//
		// A deep link also forces this even when a project path IS already loaded: DeepLinkActivity
		// routes here only when it believes a live instance already exists to handle the request via
		// onNewIntent, but that check can be stale (see ActionContextProvider.getLiveActivity()'s docs)
		// -- Android may spin up this genuinely new instance instead, which inherits whatever project
		// ProjectManagerImpl's process-wide singleton was last holding, not necessarily the one this
		// deep link actually targets. Comparing against the project directory's name (matching how
		// projects live directly under Environment.PROJECTS_DIR) catches that mismatch without an
		// extra disk scan.
		val projectDirPath = ProjectManagerImpl.getInstance().projectDirPath
		val deepLinkTargetsAnotherProject =
			deepLinkRequest != null &&
				!isDeepLinkTargetOfOpenProject(projectDirPath, deepLinkRequest.projectName, projectsRoot())
		if (projectDirPath.isBlank() || deepLinkTargetsAnotherProject) {
			log.warn("No matching project available in EditorActivity.onCreate(); returning to MainActivity")
			startActivity(
				Intent(this, MainActivity::class.java).apply {
					deepLinkRequest?.let {
						putExtra(DeepLinkRequest.EXTRA_KEY, it)
						// Marks this as a re-delivery rather than a fresh tap, so MainActivity applies its
						// consumed gate here and only here.
						putExtra(EditorIntentExtras.EXTRA_REFORWARDED_DEEP_LINK, true)
					}
					// This branch is reachable far more often now (any deepLinkTargetsAnotherProject
					// mismatch, not just a rare cold process-death recreate) -- without CLEAR_TOP, a
					// MainActivity instance already lower in the back stack (Main -> Open Project ->
					// Editor) would get a stacked duplicate instead of being reused, leaving back-press
					// landing on the stale earlier instance instead of exiting.
					addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
				},
			)
			finish()
			return
		}

		// The deep link's project already matches what's loaded (a stale liveness check spun up this
		// new instance instead of redelivering via onNewIntent) -- forward its file/line/column
		// request through the normal PendingFileRequest pipeline so postProjectInit still applies it
		// once the project finishes initializing, instead of silently dropping it here.
		deepLinkRequest?.fileRequest?.let { armPendingFileRequest(intent, it) }
		// Consumed here -- mirror EditorHandlerActivity.onNewIntent's own drain of this same extra,
		// so a launch intent redelivered verbatim after process death doesn't re-navigate to the
		// same file/line a second time. Recorded in consumedDeepLinkRequests too: the removeExtra
		// alone doesn't survive process death (see that field's docs).
		deepLinkRequest?.let {
			consumedDeepLinkRequests.add(it)
			intent.removeExtra(DeepLinkRequest.EXTRA_KEY)
		}

		editorViewModel.isBuildInProgress = false
		editorViewModel.isInitializing = false

		mLifecycleObserver = EditorActivityLifecyclerObserver()

		Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
		if (isAtLeastR() && !Shizuku.pingBinder()) {
			lifecycleScope.launch { wadbConnectionViewModel.start(this@BaseEditorActivity) }
		}

		appLogsCoordinator =
			AppLogsCoordinator(appLogsViewModel)
				.also(lifecycle::addObserver)
		LogsProvider.attach(appLogsViewModel, ideLogsViewModel)

		this.optionsMenuInvalidator = Runnable { super.invalidateOptionsMenu() }

		loadUserSnippets()
		loadPluginSnippets()
		IDEApplication.getPluginManager()?.setSnippetRefreshListener { pluginId ->
			refreshPluginSnippets(pluginId)
		}
		registerLanguageServers()

		onBackPressedDispatcher.addCallback(this, onBackPressedCallback)
		mLifecycleObserver?.let {
			lifecycle.addObserver(it)
		}

		setupToolbar()
		setupDrawers()
		content.tabs.addOnTabSelectedListener(this)

		setupStateObservers()
		setupFullscreenObserver()
		setupBottomSheetObserver()
		setupViews()

		fullscreenManager =
			FullscreenManager(
				contentBinding = content,
				bottomSheetBehavior = editorBottomSheet!!,
				closeDrawerAction = {
					binding.editorDrawerLayout.closeDrawer(GravityCompat.START)
				},
				onFullscreenToggleRequested = {
					editorViewModel.toggleFullscreen()
				},
			).also {
				it.bind()
				it.render(editorViewModel.isFullscreen, animate = false)
			}

		setupContainers()
		setupDiagnosticInfo()

		uiDesignerResultLauncher =
			registerForActivityResult(
				StartActivityForResult(),
				this::handleUiDesignerResult,
			)

		content.bottomSheet.binding.buildStatus.buildStatusLayout.setOnLongClickListener {
			showTooltip(tag = TooltipTag.EDITOR_BUILD_STATUS)
			true
		}

		feedbackButtonManager =
			FeedbackButtonManager(
				activity = this,
				feedbackFab = binding.fabFeedback.root,
				getLogContent = ::getLogContent,
				getMetricsAttachment = ::metricsAttachmentForFeedback,
			)
		feedbackButtonManager?.setupDraggableFab()

		setupMetricsCarousel()
		watchMemory()
		observeFileOperations()

		setupGestureDetector()

		didCompleteLiveOnCreate = true
	}

	override fun onConfigurationChanged(newConfig: Configuration) {
		super.onConfigurationChanged(newConfig)
		window?.decorView?.let { ViewCompat.requestApplyInsets(it) }
		reapplySystemBarInsetsFromRoot()
		_binding?.content?.applyBottomSheetAnchorForOrientation(newConfig.orientation)
		fullscreenManager?.render(editorViewModel.isFullscreen, animate = false)
	}

	private fun reapplySystemBarInsetsFromRoot() {
		val root = _binding?.root ?: return
		val rootInsets = ViewCompat.getRootWindowInsets(root)
		if (rootInsets == null) {
			// Insets can be temporarily unavailable right after a configuration change.
			root.post { reapplySystemBarInsetsFromRoot() }
			return
		}

		val systemBars = rootInsets.getInsets(WindowInsetsCompat.Type.systemBars())
		applyStandardInsets(systemBars)
		applyImmersiveModeInsets(systemBars)
	}

	private fun setupToolbar() {
		// Set the project name in the title TextView
		content.root.findViewById<TextView>(R.id.title_text)?.apply {
			text = editorViewModel.getProjectName()
		}

		content.editorAppBarLayout.applyResponsiveAppBarInsets(content.editorAppbarContent)

		// Set up the drawer toggle on the title toolbar (where the hamburger menu should be)
		content.titleToolbar.apply {
			val toggle =
				object : ActionBarDrawerToggle(
					this@BaseEditorActivity,
					binding.editorDrawerLayout,
					this,
					string.cd_drawer_open,
					string.cd_drawer_close,
				) {
					override fun onDrawerOpened(drawerView: View) {
						super.onDrawerOpened(drawerView)
						// Hide the keyboard when the drawer opens.
						closeKeyboard()
						// Dismiss autocomplete and other editor windows
						provideCurrentEditor()?.editor?.ensureWindowsDismissed()
						// Reflect files changed while the drawer was closed (e.g. by a plugin).
						getFileTreeFragment()?.refreshExpandedNodes()
					}
				}

			drawerToggle = toggle
			binding.editorDrawerLayout.addDrawerListener(toggle)
			toggle.syncState()

			// Set up long click listener for tooltip on the navigation icon
			post {
				var navButton: android.widget.ImageButton? = null
				for (i in 0 until childCount) {
					val child = getChildAt(i)
					if (child is android.widget.ImageButton && child.contentDescription == navigationContentDescription) {
						navButton = child
						break
					}
				}
				navButton?.apply {
					// Remove top padding to align with TextView
					setPadding(paddingLeft, 0, paddingRight, paddingBottom)
					setOnLongClickListener {
						showTooltip(tag = TooltipTag.EDITOR_TOOLBAR_NAV_ICON)
						true
					}
				}
			}
		}
	}

	/**
	 * Starts the three samplers, once per session, when the carousel is first shown.
	 *
	 * The strip lives behind [SwipeRevealLayout] and is closed on launch, so a user who never drags
	 * the app bar down never sees it -- and used to pay for it anyway: three loops reading /proc,
	 * TrafficStats and the battery every tick, three listener chains, and three renderers redrawing
	 * a chart underneath an opaque card. ADFA-5199 measured the single-chart version of this at
	 * ~19% of a core with the editor idle; there are three watchers now.
	 *
	 * Starting late rather than pausing and resuming, because a pause would leave a hole in the
	 * middle of the buffers and the renderer still positions samples by index rather than by their
	 * recorded time (ADFA-5660). A later start shortens the history without breaking that
	 * assumption, which is what `watchedSinceMillis` already exists to describe.
	 */
	private fun startMetricsSamplingIfNeeded() {
		metricsSamplingStarted = true
		if (!memoryUsageWatcher.isWatching) {
			memoryUsageWatcher.startWatching()
		}
		// isSupported too: where TrafficStats has no per-UID counters the loop clears `watching`
		// and breaks, so this gate alone relaunched a coroutine that sampled once, repainted a
		// permanently-zero chart and died -- on every single resume, for the life of the session.
		if (!networkUsageWatcher.isWatching && networkUsageWatcher.isSupported) {
			networkUsageWatcher.startWatching()
		}
		if (!powerUsageWatcher.isWatching) {
			powerUsageWatcher.startWatching()
		}
	}

	private fun onSwipeRevealDragProgress(progress: Float) {
		if (progress > 0f) {
			startMetricsSamplingIfNeeded()
		}
		_binding?.apply {
			contentCard.progress = progress
			val insetsTop = systemBarInsets?.top ?: 0
			val topInset = (insetsTop * (1f - progress)).roundToInt()

			val isLandscape =
				resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

			if (isLandscape) {
				content.editorAppbarContent.updatePadding(top = topInset)
			} else {
				content.editorAppBarLayout.updatePadding(top = topInset)
			}

			metricsCarousel.pager?.updateLayoutParams<ViewGroup.MarginLayoutParams> {
				topMargin = (insetsTop * progress).roundToInt()
			}
		}
	}

	private fun setupMetricsCarousel() {
		binding.memUsageView.root.onTwoFingerTap = ::onMetricsCarouselUndockRequested
		binding.memUsageView.metricsUndockedMessage.setOnClickListener {
			onMetricsCarouselRedockRequested()
		}

		// Ask where the carousel is before binding one here. Only one can be live at a time, and
		// the floating one outlives this activity -- so an activity recreated while it is floating
		// (a night-mode or locale change, or leaving the editor and coming back) used to bind a
		// second carousel into the strip and leave the floating one attached to a destroyed
		// activity's views, frozen, with the strip showing no sign that it had gone anywhere.
		//
		// [setMetricsCarouselUndocked] is the same call the undock request makes, so the strip
		// shows the "tap to bring them back" message and tapping it re-docks onto *this*
		// activity's controller.
		setMetricsCarouselUndocked(isMetricsCarouselUndocked())
	}

	/**
	 * A two-finger tap on the carousel asks for it to be floated. Overridden where the floating
	 * window machinery lives; a no-op here.
	 */
	protected open fun onMetricsCarouselUndockRequested() = Unit

	/** Whether the carousel is currently floating rather than docked here. */
	protected open fun isMetricsCarouselUndocked(): Boolean = false

	/** Dismisses the floating carousel window, if one is up. Overridden where docking is wired. */
	protected open fun closeFloatingMetricsCarousel() = Unit

	/** A tap on the "tap to bring them back" message asks for the floating carousel to re-dock. */
	protected open fun onMetricsCarouselRedockRequested() = Unit

	/**
	 * Swaps the carousel for the message explaining where it has gone, or back again.
	 *
	 * Only one carousel can be live at a time, so undocking moves it out of the editor. Without the
	 * message the reveal would open on an empty strip, and a window dragged off screen would leave
	 * no way back.
	 */
	@UiThread
	protected fun setMetricsCarouselUndocked(undocked: Boolean) {
		val view = _binding?.memUsageView ?: return
		view.root.setUndocked(undocked)

		if (undocked) {
			metricsCarousel.unbind()
		} else {
			metricsCarousel.bind(view)
			metricsCarousel.refresh()
		}
	}

	private fun watchMemory() {
		memoryUsageWatcher.watchProcess(Process.myPid(), PROC_IDE)
		resetMemUsageChart()
	}

	/**
	 * Plots the Gradle daemon, reported by the tooling server once a build has spawned it.
	 *
	 * The daemon is the largest of the three watched processes -- larger than the IDE and the
	 * tooling server together on a Compose project -- and it is the likeliest reason a build is slow
	 * or is killed on a small device. Until ADFA-5514 it was the one process the chart did not show.
	 */
	fun watchGradleDaemon(pid: Int) {
		memoryUsageWatcher.watchProcess(pid, PROC_GRADLE_DAEMON)
		resetMemUsageChart()
	}

	/**
	 * Stops plotting the Gradle daemon [pid], which has exited.
	 *
	 * Not on build finish: a daemon outlives the build that spawned it and goes on holding its heap
	 * while idle, which is the number worth showing on a device that is short of memory.
	 *
	 * By pid rather than by name, so a late exit cannot take out its successor's line. Removing "the
	 * Gradle daemon" would: a daemon that dies as the next build starts one is two reports racing
	 * over one row, and [watchProcess]'s `unique` has already dropped the old pid by then, so this
	 * is a no-op in exactly the case where the name would have been wrong.
	 */
	fun unwatchGradleDaemon(pid: Int) {
		memoryUsageWatcher.unwatchProcess(pid)
		resetMemUsageChart()
	}

	/**
	 * Rebuilds the memory chart for the currently watched processes. Call after starting or stopping
	 * watching a process.
	 */
	protected fun resetMemUsageChart() {
		metricsCarousel.onWatchedProcessesChanged()
	}

	override fun onPause() {
		super.onPause()
		// Sampling continues while backgrounded so the history has no gaps; the x axis assumes
		// evenly spaced samples and would otherwise misreport their age (ADFA-5486). Only the
		// carousel goes, so nothing updates a chart nobody is looking at.
		// Not while it is floating: the controller is then bound to the window's own views, and
		// unbinding would clear the watcher listeners and detach the renderers -- leaving the
		// overlay showing a chart that never updates again, which is the one state undocking
		// exists for. onResume already guards its rebind the same way.
		if (!isMetricsCarouselUndocked()) {
			metricsCarousel.unbind()
		}

		this.isDestroying = isFinishing
		getFileTreeFragment()?.saveTreeState()
	}

	override fun onResume() {
		super.onResume()
		invalidateOptionsMenu()

		val displayId = ContextCompat.getDisplayOrDefault(this).displayId
		runCatching {
			debuggerService?.maybeMoveOverlayToDisplay(displayId)
		}.onFailure { err ->
			log.warn("Unable to move debugger overlay to display {}", displayId, err)
		}

		if (!isMetricsCarouselUndocked()) {
			_binding?.let { metricsCarousel.bind(it.memUsageView) }
		}
		// Only what was already sampling, and the floating case, which shows the carousel without
		// the strip ever being dragged open. Everything else waits for the first reveal.
		if (metricsSamplingStarted || isMetricsCarouselUndocked()) {
			startMetricsSamplingIfNeeded()
		}

		if (!isMetricsCarouselUndocked()) {
			// Draw whatever was sampled while away, rather than waiting for the next tick.
			metricsCarousel.refresh()
		}

		apkInstallationViewModel.reloadStatus(this)

		try {
			getFileTreeFragment()?.listProjectFiles()
		} catch (th: Throwable) {
			log.error("Failed to update files list", th)
			flashError(string.msg_failed_list_files)
		}

		feedbackButtonManager?.loadFabPosition()
	}

	override fun onStop() {
		super.onStop()
		checkIsDestroying()
	}

	override fun onDestroy() {
		checkIsDestroying()
		preDestroy()
		super.onDestroy()
		postDestroy()
	}

	/**
	 * The project path [onSaveInstanceState] persists, and therefore the project a recreate reopens.
	 *
	 * Open because the live [IProjectManager] global is not always the right answer: while a project
	 * switch is proposed but not yet confirmed, `MainActivity.openProject`'s bookkeeping has already
	 * moved that global to the *incoming* project, so saving it would hand the successor a project
	 * the user has not agreed to open -- against a retained ViewModel still holding the previous
	 * project's tabs and buffers. [EditorHandlerActivity] overrides this to name the project that is
	 * actually staying open (ADFA-5067 review).
	 */
	protected open val projectPathForInstanceState: String
		get() = IProjectManager.getInstance().projectDirPath

	override fun onSaveInstanceState(outState: Bundle) {
		outState.putString(KEY_PROJECT_PATH, projectPathForInstanceState)
		// See consumedDeepLinkRequests' docs: a post-process-death recreate is handed the parceled
		// intent with already-drained extras still on it, and these are what stop them re-firing.
		outState.putParcelableArrayList(KEY_CONSUMED_DEEP_LINK_REQUESTS, consumedDeepLinkRequests.toSavedList())
		outState.putParcelableArrayList(KEY_CONSUMED_FILE_REQUESTS, consumedFileRequests.toSavedList())
		super.onSaveInstanceState(outState)
	}

	override fun invalidateOptionsMenu() {
		val mainHandler = mainThreadHandler
		optionsMenuInvalidator?.also {
			mainHandler.removeCallbacks(it)
			mainHandler.postDelayed(it, OPTIONS_MENU_INVALIDATION_DELAY)
		}
	}

	protected var isRemovingTab: Boolean = false

	override fun onTabSelected(tab: Tab) {
		if (isRemovingTab) {
			return
		}

		val position = tab.position

		content.editorContainer.displayedChild = position

		if (this is EditorHandlerActivity && isPluginTab(position)) {
			val pluginTabId = getPluginTabId(position)
			if (pluginTabId != null) {
				// No file is shown: listeners hear null, as when a plugin tab is first added.
				editorViewModel.displayedFileIndex = -1
				val tabManager = PluginEditorTabManager.getInstance()
				tabManager.onTabSelected(pluginTabId)
				invalidateOptionsMenu()
				return
			}
		}

		val fileIndex =
			if (this is EditorHandlerActivity) {
				getFileIndexForTabPosition(position)
			} else {
				position
			}

		if (fileIndex == -1) {
			invalidateOptionsMenu()
			return
		}

		// With the current file, not the index alone: plugins hear the switch as the index is set, and
		// may ask for the current file.
		editorViewModel.selectFile(fileIndex)

		val editorView =
			if (this is EditorHandlerActivity) {
				provideEditorAt(fileIndex)
			} else {
				provideEditorAt(position)
			}

		if (editorView == null) {
			invalidateOptionsMenu()
			return
		}

		editorView.onEditorSelected()
		editorViewModel.selectFile(fileIndex, editorView.file)
		refreshSymbolInput(editorView)
		invalidateOptionsMenu()
	}

	override fun onTabUnselected(tab: Tab) {}

	override fun onTabReselected(tab: Tab) {
		val position = tab.position
		if (this is EditorHandlerActivity && isPluginTab(position)) {
			showPluginTabPopup(tab)
			return
		}

		val pluginMenuItems =
			if (this is EditorHandlerActivity) {
				val self = this
				val fileIndex = getFileIndexForTabPosition(position)
				if (fileIndex >= 0) {
					val file = editorViewModel.getOpenedFile(fileIndex)
					val editor = getEditorAtIndex(fileIndex)
					val pluginItems =
						IDEApplication.getPluginManager()?.getFileTabMenuItems(file) ?: emptyList()
					listOf(
						FileTabMenuItem(
							id = "ide.floating.undock",
							title = getString(R.string.undock),
							tooltipTag = TooltipTag.WINDOW_UNDOCK,
						) {
							// Looked up on tap: the tab can have moved, or its file been renamed, since the
							// menu opened.
							self.undockFileTab(self.findIndexOfEditorByFile(editor?.file))
						},
					) + pluginItems
				} else {
					emptyList()
				}
			} else {
				emptyList()
			}

		showPopupWindow(
			context = this,
			anchorView = tab.view,
			pluginMenuItems = pluginMenuItems,
		)
	}

	protected abstract fun updateTabVisibility()

	override fun onGroupClick(group: DiagnosticGroup?) {
		if (group?.file?.exists() == true && FileUtils.isUtf8(group.file)) {
			doOpenFile(group.file, null)
			hideBottomSheet()
		}
	}

	override fun onDiagnosticClick(
		file: File,
		diagnostic: DiagnosticItem,
	) {
		doOpenFile(file, diagnostic.range)
		hideBottomSheet()
	}

	@JvmOverloads
	open fun handleSearchResults(
		map: Map<File, List<SearchResult>>?,
		dismissProgress: Boolean = true,
	) {
		val results = map ?: emptyMap()
		editorViewModel.onSearchResultsReady(results)

		bottomSheetViewModel.setSheetState(
			sheetState = BottomSheetBehavior.STATE_HALF_EXPANDED,
			currentTab = BottomSheetViewModel.TAB_SEARCH_RESULT,
		)
		// A pending plugin-search fan-out keeps the progress indicator up until it resolves,
		// so a query the built-in text search misses does not flash a terminal empty state.
		if (dismissProgress) {
			doDismissSearchProgress()
		}
	}

	open fun setSearchResultAdapter(adapter: SearchListAdapter) {
		content.bottomSheet.setSearchResultAdapter(adapter)
	}

	open fun setDiagnosticsAdapter(adapter: DiagnosticsAdapter) {
		content.bottomSheet.setDiagnosticsAdapter(adapter)
	}

	open fun hideBottomSheet() {
		bottomSheetViewModel.setSheetState(sheetState = STATE_COLLAPSED)
	}

	private fun updateBottomSheetState(state: BottomSheetViewModel.SheetState = BottomSheetViewModel.SheetState.EMPTY) {
		when (state.sheetState) {
			BottomSheetBehavior.STATE_DRAGGING, BottomSheetBehavior.STATE_SETTLING -> return
		}
		log.debug("updateSheetState: {}", state)
		content.bottomSheet.setCurrentTab(state.currentTab)
		if (editorBottomSheet?.state != state.sheetState) {
			editorBottomSheet?.state = state.sheetState
		}
	}

	open fun handleDiagnosticsResultVisibility(errorVisible: Boolean) {
		content.bottomSheet.handleDiagnosticsResultVisibility(errorVisible)
	}

	open fun handleSearchResultVisibility(errorVisible: Boolean) {
		content.bottomSheet.handleSearchResultVisibility(errorVisible)
	}

	open fun showFirstBuildNotice() {
		newMaterialDialogBuilder(this)
			.setPositiveButton(android.R.string.ok, null)
			.setTitle(string.title_first_build)
			.setMessage(getString(string.msg_first_build, getString(string.app_name)))
			.setCancelable(false)
			.create()
			.show()
	}

	open fun getFileTreeFragment(): FileTreeFragment? {
		if (filesTreeFragment?.isAdded != true) {
			filesTreeFragment = findFileTreeFragment(supportFragmentManager)
		}
		return filesTreeFragment
	}

	private fun findFileTreeFragment(manager: FragmentManager): FileTreeFragment? {
		for (fragment in manager.fragments) {
			if (fragment is FileTreeFragment) {
				return fragment
			}
			findFileTreeFragment(fragment.childFragmentManager)?.let { return it }
		}
		return null
	}

	/**
	 * Writes the status line. Open so the subclass that shares the line with Quick Build can see
	 * every write, including the debugger's here, and hand the line's ownership to the writer.
	 */
	open fun doSetStatus(
		text: CharSequence,
		@GravityInt gravity: Int = Gravity.CENTER,
	) {
		editorViewModel.statusText = text
		editorViewModel.statusGravity = gravity
	}

	fun refreshSymbolInput() {
		provideCurrentEditor()?.also { refreshSymbolInput(it) }
	}

	fun refreshSymbolInput(editor: CodeEditorView) {
		content.bottomSheet.refreshSymbolInput(editor)
	}

	private fun checkIsDestroying() {
		if (!isDestroying && isFinishing) {
			isDestroying = true
		}
	}

	private fun handleUiDesignerResult(result: ActivityResult) {
		if (result.resultCode != RESULT_OK || result.data == null) {
			log.warn(
				"UI Designer returned invalid result: resultCode={}, data={}",
				result.resultCode,
				result.data,
			)
			return
		}

		val data = result.data!!
		val generatedXml = data.getStringExtra(UIDesignerActivity.RESULT_GENERATED_XML)

		if (TextUtils.isEmpty(generatedXml)) {
			log.warn("UI Designer returned blank generated XML code")
			return
		}

		editorActivityScope.launch {
			val injectionSuccess = handleStringsInjection(data)

			if (injectionSuccess) {
				withContext(Dispatchers.Main) { applyGeneratedXmlToEditor(generatedXml!!) }
			} else {
				log.warn("Aborting layout update due to string injection failure.")
			}
		}
	}

	private suspend fun handleStringsInjection(data: Intent): Boolean {
		val stringsXml = data.getStringExtra(UIDesignerActivity.EXTRA_GENERATED_STRINGS)
		val layoutFilePath = data.getStringExtra(UIDesignerActivity.EXTRA_LAYOUT_FILE_PATH)

		if (stringsXml.isNullOrBlank()) return true

		if (layoutFilePath.isNullOrBlank()) {
			log.warn("Skipping string injection: generated strings present but layout file path is missing.")
			return false
		}

		val result = StringsXmlInjector.inject(layoutFilePath, stringsXml)

		result.onFailure { error ->
			log.error("String injection failed", error)
			withContext(Dispatchers.Main) {
				val message =
					when (error) {
						is StringsInjectionException -> getString(error.messageRes)
						else -> getString(string.msg_strings_injection_failed)
					}
				flashError(message)
			}
		}

		return result.isSuccess
	}

	private fun applyGeneratedXmlToEditor(generatedXml: String) {
		val view = provideCurrentEditor()
		val text =
			view?.editor?.text ?: run {
				log.warn("No file opened to append UI designer result")
				return
			}

		val endLine = text.lineCount - 1
		text.replace(0, 0, endLine, text.getColumnCount(endLine), generatedXml)
	}

	private fun setupDrawers() {
		// Note: Drawer toggle is now set up in setupToolbar() on the title toolbar
		// This method only sets up the drawer layout behavior
		binding.apply {
			editorDrawerLayout.apply {
				childId = contentCard.id
				translationBehaviorStart =
					ContentTranslatingDrawerLayout.TranslationBehavior.FULL
				translationBehaviorEnd =
					ContentTranslatingDrawerLayout.TranslationBehavior.FULL
				setScrimColor(Color.TRANSPARENT)
			}
			drawerSidebar.applyRootSystemInsetsAsPadding(applyTop = true)
		}
	}

	private fun onUpdateProgressBarVisibility() {
		log.debug(
			"onBuildStatusChanged: isInitializing: ${editorViewModel.isInitializing}, isBuildInProgress: ${editorViewModel.isBuildInProgress}, isIndexing: ${editorViewModel.isIndexing}",
		)
		val visible = isStatusOwnedElsewhere || editorViewModel.isIndexing
		content.progressIndicator.visibility = if (visible) View.VISIBLE else View.GONE
		invalidateOptionsMenu()
	}

	/*
	 * Whether a build, project initialization or debugger start owns the progress bar and status slot.
	 * An internal build owns the same Gradle slot as a user build, but it does NOT relabel the Run
	 * button: the cancel affordance stays keyed off isBuildInProgress.
	 */
	private val isStatusOwnedElsewhere: Boolean
		get() =
			editorViewModel.isBuildInProgress ||
				editorViewModel.isInternalBuildInProgress ||
				editorViewModel.isInitializing ||
				isDebuggerStarting

	private fun onIndexingStateChanged(state: IndexingState) {
		val wasIndexing = editorViewModel.isIndexing
		editorViewModel.onIndexingStateChanged(state)
		if (editorViewModel.isIndexing != wasIndexing) {
			onUpdateProgressBarVisibility()
		}
		onUpdateIndexingStatus()
	}

	private fun onUpdateIndexingStatus() {
		editorViewModel.updateIndexingStatus(isStatusOwnedElsewhere) { state ->
			IndexingStatusFormatter.format(
				state,
				jarCounts = { done, total -> getString(string.status_indexing_classes, done, total) },
				percent = { pct -> getString(string.status_indexing_percent, pct) },
				percentWithEta = { pct, left -> getString(string.status_indexing_percent_eta, pct, left) },
				lessThanMinute = { getString(string.status_indexing_less_than_minute) },
				minutesLeft = { min ->
					resources.getQuantityString(R.plurals.status_indexing_minutes_left, min, min)
				},
			)
		}
	}

	/*
	 * Deferred to the next main-loop message: the callbacks that clear a slot-owning flag often
	 * write their final status (e.g. "Build was cancelled") after clearing it, and the indexing
	 * text must replace that write rather than be overwritten by it.
	 */
	private fun postIndexingStatusUpdate() {
		lifecycleScope.launch(Dispatchers.Main) { onUpdateIndexingStatus() }
	}

	private fun setupStateObservers() {
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.CREATED) {
				launch {
					// should be active from CREATED through DESTROYED because
					// debugger connection updates can happen in the background
					// which won't be reported if we use Lifecycle.State.STARTED
					debuggerViewModel.connectionState.collectLatest { state ->
						onDebuggerConnectionStateChanged(state)
					}
				}

				launch {
					debuggerViewModel.debugeePackageFlow.collectLatest { newPackage ->
						debuggerService?.targetPackage = newPackage
					}
				}
			}
		}

		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.STARTED) {
				launch {
					bottomSheetViewModel.sheetState.collectLatest { state ->
						updateBottomSheetState(state = state)
					}
				}

				if (isAtLeastR()) {
					launch {
						wadbConnectionViewModel.status.collectLatest { status ->
							onUpdateWadbConnectionStatus(status)
						}
					}
				}

				launch {
					ProjectManagerImpl
						.getInstance()
						.indexingServiceManager.state
						.collect { state -> onIndexingStateChanged(state) }
				}
			}
		}

		editorViewModel._isBuildInProgress.observe(this) { inProgress ->
			onUpdateProgressBarVisibility()
			postIndexingStatusUpdate()
			// The bottom sheet's collapsed header follows the status line's height; while the
			// build narrates one line per task it only grows, or the peek jumps on every task.
			content.bottomSheet.setBuildNarrating(inProgress == true)
		}
		editorViewModel._isInternalBuildInProgress.observe(this) {
			onUpdateProgressBarVisibility()
			postIndexingStatusUpdate()
		}
		editorViewModel._isInitializing.observe(this) {
			onUpdateProgressBarVisibility()
			postIndexingStatusUpdate()
		}
		editorViewModel._statusText.observe(this) {
			content.bottomSheet.setStatus(
				it.first,
				it.second,
			)
		}

		editorViewModel.observeFiles(this) {
			updateTabVisibility()
			invalidateOptionsMenu()
		}
	}

	@RequiresApi(Build.VERSION_CODES.R)
	private fun onUpdateWadbConnectionStatus(status: WADBConnectionViewModel.ConnectionStatus) {
		when (status) {
			// Unknown status, do nothing
			WADBConnectionViewModel.ConnectionStatus.Unknown -> {
				Unit
			}

			// Pairing process has started, do nothing
			WADBConnectionViewModel.ConnectionStatus.Pairing -> {
				Unit
			}

			WADBConnectionViewModel.ConnectionStatus.Paired -> {
				// Debugging does not need the pairing: never hide an attached session behind it.
				if (debuggerViewModel.connectionState.value >= DebuggerConnectionState.ATTACHED) return

				// show debugger UI after pairing is successful
				bottomSheetViewModel.setSheetState(
					sheetState = BottomSheetBehavior.STATE_EXPANDED,
					currentTab = BottomSheetViewModel.TAB_DEBUGGER,
				)

				debuggerViewModel.currentView = DebuggerFragment.VIEW_WADB_PAIRING
			}

			WADBConnectionViewModel.ConnectionStatus.PairingFailed -> {
				flashError(getString(string.notification_adb_pairing_failed_title))
			}

			// These are handled by WADBPermissionFragment
			is WADBConnectionViewModel.ConnectionStatus.SearchingConnectionPort -> {
				Unit
			}

			WADBConnectionViewModel.ConnectionStatus.ConnectionPortNotFound -> {
				Unit
			}

			is WADBConnectionViewModel.ConnectionStatus.Connecting -> {
				Unit
			}

			is WADBConnectionViewModel.ConnectionStatus.ConnectionFailed -> {
				Unit
			}

			WADBConnectionViewModel.ConnectionStatus.Connected -> {
				debuggerViewModel.currentView = DebuggerFragment.VIEW_DEBUGGER
			}
		}
	}

	private fun setupFullscreenObserver() {
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.STARTED) {
				editorViewModel.uiState.collectLatest { uiState ->
					fullscreenManager?.render(uiState.isFullscreen, animate = true)
					updateSwipeRevealDragState()
				}
			}
		}
	}

	private fun setupBottomSheetObserver() {
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.STARTED) {
				bottomSheetViewModel.sheetState.collectLatest { _ ->
					updateSwipeRevealDragState()
				}
			}
		}
	}

	private fun updateSwipeRevealDragState() {
		val isFullscreen = editorViewModel.isFullscreen
		val isBottomSheetOpen =
			bottomSheetViewModel.sheetBehaviorState != STATE_COLLAPSED &&
				bottomSheetViewModel.sheetBehaviorState != STATE_HIDDEN
		binding.swipeReveal.setVerticalDragEnabled(!isFullscreen && !isBottomSheetOpen)
	}

	private fun setupViews() {
		setupNoEditorView()
		setupBottomSheet()

		if (!app.prefManager.getBoolean(
				KEY_BOTTOM_SHEET_SHOWN,
			) &&
			bottomSheetViewModel.sheetBehaviorState != BottomSheetBehavior.STATE_EXPANDED
		) {
			bottomSheetViewModel.setSheetState(BottomSheetBehavior.STATE_EXPANDED)
			mainThreadHandler.removeCallbacks(bottomSheetOnboardingCollapseRunnable)
			mainThreadHandler.postDelayed(bottomSheetOnboardingCollapseRunnable, 1500)
		}

		binding.contentCard.progress = 0f
		binding.swipeReveal.dragListener =
			object : SwipeRevealLayout.OnDragListener {
				override fun onDragStateChanged(
					swipeRevealLayout: SwipeRevealLayout,
					state: Int,
				) {
				}

				override fun onDragProgress(
					swipeRevealLayout: SwipeRevealLayout,
					progress: Float,
				) {
					onSwipeRevealDragProgress(progress)
				}
			}
	}

	private var lastDebuggerState = DebuggerConnectionState.DETACHED

	protected open fun onDebuggerConnectionStateChanged(state: DebuggerConnectionState) {
		log.debug("onDebuggerConnectionStateChanged: {}", state)
		// Not only ATTACHED: a recreated editor can take over an app that is paused, and with a breakpoint
		// right after the attach, the stop can be the first state seen.
		if (state >= DebuggerConnectionState.ATTACHED) {
			ensureDebuggerServiceBound()
		}

		debuggerService?.onConnectionStateUpdated(newState = state)
		val justAttached = lastDebuggerState < DebuggerConnectionState.ATTACHED && state >= DebuggerConnectionState.ATTACHED
		lastDebuggerState = state
		if (justAttached || state == DebuggerConnectionState.ATTACHED) {
			// if a VM was just attached, make sure the debugger fragment is visible
			bottomSheetViewModel.setSheetState(
				sheetState = BottomSheetBehavior.STATE_HALF_EXPANDED,
				currentTab = BottomSheetViewModel.TAB_DEBUGGER,
			)
		}

		if (state == DebuggerConnectionState.AWAITING_BREAKPOINT && debuggerViewModel.debugClient.consumeNewStop()) {
			// breakpoint hit, ensure IDE is in foreground
			debuggerViewModel.switchToIde(context = this)
		}

		postStopDebuggerServiceIfNotConnected()
	}

	private fun setupNoEditorView() {
		content.noEditorLayout.setOnLongClickListener {
			showTooltip(tag = TooltipTag.EDITOR_PROJECT_OVERVIEW)
			true
		}
		content.noEditorSummary.movementMethod = LinkMovementMethod()
		val sb = SpannableStringBuilder()
		val indentParent = 80
		val indentChild = 140

		fun appendHierarchicalText(textRes: Int) {
			val text = getStringWithAppName(textRes, getString(string.app_name))
			text.split("\n").forEach { line ->
				val trimmed = line.trimStart()

				val margin =
					when {
						trimmed.startsWith("-") -> indentChild
						trimmed.startsWith("•") -> indentParent
						else -> 0
					}

				val spannable = SpannableString("$trimmed\n")

				if (margin > 0) {
					spannable.setSpan(
						LeadingMarginSpan.Standard(margin, margin),
						0,
						spannable.length,
						Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
					)
				}

				sb.append(spannable)
			}
		}

		appendHierarchicalText(string.msg_drawer_for_files)
		sb.append("\n")
		appendHierarchicalText(string.msg_swipe_for_output)
		sb.append("\n")
		appendHierarchicalText(string.msg_help_hint)

		content.noEditorSummary.apply {
			text = sb
			setOnLongClickListener {
				content.noEditorLayout.performLongClick()
				true
			}
		}
	}

	private fun setupBottomSheet() {
		editorBottomSheet = BottomSheetBehavior.from<View>(content.bottomSheet)
		BuildOutputProvider.setBottomSheet(content.bottomSheet)
		val cb =
			object : BottomSheetBehavior.BottomSheetCallback() {
				override fun onStateChanged(
					bottomSheet: View,
					newState: Int,
				) {
					// update the sheet state so that the ViewModel is in sync
					bottomSheetViewModel.setSheetState(sheetState = newState)
					if (newState == BottomSheetBehavior.STATE_EXPANDED) {
						provideCurrentEditor()?.editor?.ensureWindowsDismissed()
					}
				}

				override fun onSlide(
					bottomSheet: View,
					slideOffset: Float,
				) {
					content.apply {
						val safeOffset = slideOffset.coerceAtLeast(0f)
						val editorScale = 1 - safeOffset * (1 - EDITOR_CONTAINER_SCALE_FACTOR)
						this.bottomSheet.onSlide()
						this.viewContainer.scaleX = editorScale
						this.viewContainer.scaleY = editorScale
					}
				}
			}

		bottomSheetCallback = cb
		editorBottomSheet?.addBottomSheetCallback(cb)

		val observer: OnGlobalLayoutListener =
			object : OnGlobalLayoutListener {
				override fun onGlobalLayout() {
					contentCardRealHeight = binding.contentCard.height
					content.also {
						it.realContainer.pivotX = it.realContainer.width.toFloat() / 2f
						it.realContainer.pivotY =
							(it.realContainer.height.toFloat() / 2f) + (
								systemBarInsets?.run { bottom - top }
									?: 0
							)
						it.viewContainer.viewTreeObserver.removeOnGlobalLayoutListener(this)
					}
				}
			}

		content.apply {
			viewContainer.viewTreeObserver.addOnGlobalLayoutListener(observer)
			applyBottomSheetAnchorForOrientation(resources.configuration.orientation)
		}
	}

	private fun setupDiagnosticInfo() {
		val gd = GradientDrawable()
		gd.shape = GradientDrawable.RECTANGLE
		gd.setColor(-0xdededf)
		gd.setStroke(1, -0x1)
		gd.cornerRadius = 8f
		diagnosticInfoBinding?.root?.background = gd
		diagnosticInfoBinding?.root?.visibility = View.GONE
	}

	private fun setupContainers() {
		handleDiagnosticsResultVisibility(true)
		handleSearchResultVisibility(true)
	}

	private fun onSoftInputChanged() {
		if (!isDestroying) {
			invalidateOptionsMenu()
			content.bottomSheet.onSoftInputChanged()
		}
	}

	fun setEditorSearchModeActive(isActive: Boolean) {
		contentOrNull?.bottomSheet?.setSearchModeActive(isActive)
	}

	private fun observeFileOperations() {
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.STARTED) {
				fileManagerViewModel.operationResult.collect { result ->
					when (result) {
						is FileOpResult.Success -> {
							flashMessage(
								result.messageRes,
								FlashType.SUCCESS,
							)
						}

						is FileOpResult.Error -> {
							flashMessage(result.messageRes, FlashType.ERROR)
						}
					}
				}
			}
		}
	}

	private fun setupGestureDetector() {
		gestureDetector =
			GestureDetector(
				this,
				object : GestureDetector.SimpleOnGestureListener() {
					override fun onFling(
						e1: MotionEvent?,
						e2: MotionEvent,
						velocityX: Float,
						velocityY: Float,
					): Boolean {
						if (e1 == null) return false

						val diffX = e2.x - e1.x
						val diffY = e2.y - e1.y

						val isVerticalSwipe = abs(diffY) > abs(diffX)
						val isHorizontalSwipe = abs(diffX) > abs(diffY)

						val hasDownFlingDistance = diffY > flingDistanceThreshold
						val hasUpFlingDistance = diffY < -flingDistanceThreshold

						val hasVerticalVelocity = abs(velocityY) > flingVelocityThreshold
						val hasHorizontalVelocity = abs(velocityX) > flingVelocityThreshold
						val hasRightFlingDistance = diffX > flingDistanceThreshold

						val screenHeight = resources.displayMetrics.heightPixels
						val bottomEdgeThreshold = screenHeight - topEdgeThreshold

						val startedNearTopEdge = e1.y < topEdgeThreshold
						val startedNearBottomEdge = e1.y > bottomEdgeThreshold
						val isTopEdgeDismissFling =
							isVerticalSwipe &&
								hasVerticalVelocity &&
								startedNearTopEdge &&
								hasDownFlingDistance
						val isBottomEdgeDismissFling =
							isVerticalSwipe &&
								hasVerticalVelocity &&
								startedNearBottomEdge &&
								hasUpFlingDistance
						val isDrawerOpenFling =
							hasRightFlingDistance &&
								hasHorizontalVelocity &&
								isHorizontalSwipe

						val isBottomSheetOpen =
							bottomSheetViewModel.sheetBehaviorState != STATE_COLLAPSED &&
								bottomSheetViewModel.sheetBehaviorState != STATE_HIDDEN

						if (isBottomSheetOpen) {
							return false
						}

						if (isTopEdgeDismissFling && editorViewModel.isFullscreen) {
							editorViewModel.exitFullscreen()
							return true
						}

						if (isBottomEdgeDismissFling && editorViewModel.isFullscreen) {
							editorViewModel.exitFullscreen()
							return true
						}

						// Preserve the editor interaction area; drawer gestures are only enabled on the empty state.
						val noFilesOpen = content.viewContainer.displayedChild == 1
						if (!noFilesOpen) {
							return false
						}

						// Filter out diagonal flings so only an intentional right swipe opens the drawer.
						// A horizontal fling that started on the bottom-sheet tab strip is the user
						// scrolling tabs, not asking for the drawer; one that started on the metrics
						// carousel is the user paging it backwards.
						if (isDrawerOpenFling &&
							!isTouchOnBottomSheetTabs(e1) &&
							!isTouchOnMetricsCarousel(e1)
						) {
							binding.editorDrawerLayout.openDrawer(GravityCompat.START)
							return true
						}

						return false
					}
				},
			)
	}

	override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
		// Pass the event to our gesture detector first
		if (ev != null) {
			gestureDetector?.onTouchEvent(ev)
		}
		// Then, let the default dispatching happen
		return super.dispatchTouchEvent(ev)
	}

	private fun isTouchOnBottomSheetTabs(ev: MotionEvent): Boolean {
		val tabs = contentOrNull?.bottomSheet?.binding?.tabs ?: return false
		return containsTouch(tabs, ev)
	}

	private fun isTouchOnMetricsCarousel(ev: MotionEvent): Boolean {
		val binding = _binding ?: return false

		// A left-to-right fling pages the carousel *backwards*, so there is nothing for it to do
		// on the first page -- which is the page the carousel opens on. Excluding the strip
		// regardless left the documented right-swipe drawer gesture dead over the whole panel
		// while doing nothing in its place.
		if (binding.memUsageView.metricsPager.currentItem <= 0) {
			return false
		}

		// The carousel is laid out at the top of the reveal even while the content card covers it,
		// and siblings do not clip each other, so getGlobalVisibleRect reports it visible either
		// way. Without this check the drawer gesture would be dead over the top of a closed editor.
		if (binding.swipeReveal.dragProgress <= 0f) {
			return false
		}

		// The pager, not the whole strip: the title and its row are not something the carousel
		// pages from, and MetricsCarouselLayout has already walled that row off from every
		// ancestor, so a fling there would otherwise be swallowed twice over.
		return containsTouch(binding.memUsageView.metricsPager, ev)
	}

	private fun containsTouch(
		view: View,
		ev: MotionEvent,
	): Boolean {
		if (!view.isShown) return false

		// getLocationOnScreen, not getGlobalVisibleRect: the latter reports window coordinates --
		// ViewRootImpl intersects with the window and never offsets by its position on screen --
		// while rawX/rawY are screen coordinates. In split-screen or freeform the window origin is
		// not zero, so the two disagree and the hit test lands somewhere else entirely.
		// SwipeRevealLayout.isTouchInDragHandle already uses this idiom.
		val location = IntArray(2)
		view.getLocationOnScreen(location)
		val x = ev.rawX.toInt()
		val y = ev.rawY.toInt()
		return x >= location[0] && x < location[0] + view.width &&
			y >= location[1] && y < location[1] + view.height
	}

	private fun showTooltip(tag: String) {
		TooltipManager.showIdeCategoryTooltip(
			context = this,
			anchorView = content.projectActionsToolbar,
			tag = tag,
		)
	}

	private fun getLogContent(): String? {
		val pagerAdapter = binding.content.bottomSheet.pagerAdapter

		val candidateTabs =
			buildList {
				add(bottomSheetViewModel.currentTab)
				add(BottomSheetViewModel.TAB_BUILD_OUTPUT)
				add(BottomSheetViewModel.TAB_APPLICATION_LOGS)
				add(BottomSheetViewModel.TAB_IDE_LOGS)
			}.distinct()

		candidateTabs.forEach { tabIndex ->
			val fragment = pagerAdapter.getFragmentAtIndex<Fragment>(tabIndex)
			if (fragment is ShareableOutputFragment) {
				val shareable = fragment.getShareableContent().trim()
				if (shareable.isNotEmpty()) {
					return shareable
				}
			}
		}

		return null
	}
}
