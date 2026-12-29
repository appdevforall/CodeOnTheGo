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
package org.appdevforall.codeonthego.lsp.java

import androidx.annotation.VisibleForTesting
import com.itsaky.androidide.zipfs2.listing.JarListingCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSelectedEvent
import org.appdevforall.codeonthego.indexing.jvm.JarIndexingService
import org.appdevforall.codeonthego.indexing.jvm.JvmGeneratedIndexingService
import org.appdevforall.codeonthego.indexing.jvm.JvmLibraryIndexingService
import org.appdevforall.codeonthego.indexing.jvm.JvmModuleOutputIndexingService
import org.appdevforall.codeonthego.javac.services.fs.CacheFSInfoSingleton
import org.appdevforall.codeonthego.javac.services.fs.CachedJarFileSystem
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider.closeAll
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider.detachAll
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.api.IServerSettings
import org.appdevforall.codeonthego.lsp.debug.DebugClientConnectionResult
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSession
import org.appdevforall.codeonthego.lsp.java.debug.JavaDebugAdapter
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.lsp.java.loader.JavaCompilerLoader
import org.appdevforall.codeonthego.lsp.java.models.JavaServerSettings
import org.appdevforall.codeonthego.lsp.java.providers.snippet.JavaSnippetRepository
import org.appdevforall.codeonthego.lsp.java.utils.AnalyzeTimer
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.lsp.models.FailureType
import org.appdevforall.codeonthego.lsp.models.FormatCodeParams
import org.appdevforall.codeonthego.lsp.models.LSPFailure
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.FileManager.getActiveDocumentCount
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.utils.DocumentUtils
import org.appdevforall.codeonthego.utils.VMUtils
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException

class JavaLanguageServer(
	private val loader: JavaCompilerLoader = JavaCompilerLoader(BaseApplication.baseInstance),
) : ILanguageServer {
	override var client: ILanguageClient? = null
		private set

	private var _settings: IServerSettings? = null
	private var selectedFile: Path? = null
	private val timer = AnalyzeTimer { analyzeSelected() }

	private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private var indexingStateCollectorJob: Job? = null

	// Lifecycle of the isolated javac session (extracted + DexClassLoader-loaded lazily via
	// `loader`), which setupWithProject() defers instead of loading eagerly (ADFA-5052,
	// extended by ADFA-5053 to also gate the carrier-APK load). All reads/writes of
	// pendingWorkspace and compilerLifecycle go through compilerLifecycleLock, held for the
	// *entire* reset/shutdown, not just the decision to run one -- otherwise a concurrent
	// request could use a session mid-teardown, or shutdown() could destroy state a reset is
	// still rebuilding.
	private enum class CompilerLifecycle { PENDING, RESETTING, INITIALIZED, SHUTDOWN }

	private val compilerLifecycleLock = ReentrantLock()

	// Guarded by compilerLifecycleLock.
	private var pendingWorkspace: Workspace? = null
	private var compilerLifecycle = CompilerLifecycle.PENDING
	private var codeActionsRegistered = false

	/**
	 * Whether the javac session exists, which is what decides [shutdown]'s javac teardown: only the
	 * session holds javac state. Not the same as INITIALIZED: a re-sync sets the lifecycle back to
	 * PENDING while the previous project's session is still alive, and a reset that failed partway
	 * may have built compilers. Exposed for the same reason as [isShutDown].
	 */
	@VisibleForTesting
	internal val hasUsedJavac: Boolean
		get() = compilerLifecycleLock.withLock { loader.currentSession() != null }

	/**
	 * Whether [shutdown] has run. Exposed because the lifecycle is otherwise unobservable from
	 * outside -- every path returns an empty result for its own reasons, so a test cannot tell
	 * "refused because shut down" from "no project yet" without it.
	 */
	@VisibleForTesting
	internal val isShutDown: Boolean
		get() = shutdownRequested

	// Set first thing in shutdown(), outside the lock, so nothing builds javac state while a deferred
	// teardown waits for the lock.
	@Volatile
	private var shutdownRequested = false

	/** Completes once [shutdown]'s javac teardown has run; it may wait for a reset in flight. */
	@VisibleForTesting
	@Volatile
	internal var teardown: CompletableFuture<Void>? = null
		private set

	val settings: IServerSettings
		get() {
			return _settings ?: JavaServerSettings
				.getInstance()
				.also { _settings = it }
		}

	override val serverId: String = SERVER_ID

	override val debugAdapter: IDebugAdapter = JavaDebugAdapter()

	companion object {
		const val SERVER_ID = "ide.lsp.java"
		private val log = LoggerFactory.getLogger(JavaLanguageServer::class.java)

		// The latest teardown that shutdown() deferred. The JAR and file-attribute caches it clears are
		// static, so the next server's reset waits for it rather than have its new state cleared.
		@Volatile
		private var lastTeardown: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
	}

	init {
		applySettings(JavaServerSettings.getInstance())

		if (!EventBus.getDefault().isRegistered(this)) {
			EventBus.getDefault().register(this)
		}

		val indexingServiceManager = ProjectManagerImpl.getInstance().indexingServiceManager
		val context = BaseApplication.baseInstance
		val tracker = indexingServiceManager.progressTracker
		val unreadableJarFilter = indexingServiceManager::filterNewlyUnreadableJars
		indexingServiceManager.register(
			service =
				JvmLibraryIndexingService(
					context = context,
					progressTracker = tracker,
					unreadableJarFilter = unreadableJarFilter,
				),
		)
		indexingServiceManager.register(
			service =
				JvmGeneratedIndexingService(
					context = context,
					progressTracker = tracker,
					unreadableJarFilter = unreadableJarFilter,
				),
		)
		indexingServiceManager.register(
			service =
				JvmModuleOutputIndexingService(
					context = context,
					progressTracker = tracker,
					unreadableJarFilter = unreadableJarFilter,
				),
		)

		// Independent of javac -- reads its own snippet assets from lsp/java's (resident) assets,
		// so this doesn't need to wait for the carrier.
		JavaSnippetRepository.init()
	}

	override fun shutdown() {
		shutdownRequested = true
		(this.debugAdapter as? AutoCloseable?)?.close()
		EventBus.getDefault().unregister(this)
		timer.cancel()
		serverScope.cancel()
		// Runs on the main thread (onPause), so it must not wait out a reset or a compiler build that
		// holds the lock: the teardown then runs on a daemon thread once the lock is free.
		if (compilerLifecycleLock.tryLock()) {
			try {
				tearDownJavacState()
			} finally {
				compilerLifecycleLock.unlock()
			}
			teardown = CompletableFuture.completedFuture(null)
		} else {
			val done = CompletableFuture<Void>()
			teardown = done
			lastTeardown = done
			thread(isDaemon = true, name = "JavaLanguageServerShutdown") {
				compilerLifecycleLock.withLock { tearDownJavacState() }
				done.complete(null)
			}
		}
	}

	// Guarded by compilerLifecycleLock. Never throws: every step goes through tearDown().
	private fun tearDownJavacState() {
		var fileManagersClosed: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
		loader.currentSession()?.let { session ->
			// Before closing: the session's action objects (bound to its DexClassLoader) would otherwise
			// stay wired into the shared, app-wide editor actions menu.
			tearDown("code actions") { session.unregisterCodeActions() }
			codeActionsRegistered = false
			tearDown("javac session") { fileManagersClosed = loader.close() }
		}
		// Whatever the lifecycle: project open fills this file-attribute cache and reads the boot
		// classpath through the cached JAR file systems (ModuleProject.indexClasspaths()) even when
		// no Java file is ever used, and a JAR whose listing changed leaves a retired file system.
		tearDown("file attribute cache") { CacheFSInfoSingleton.clearCache() }
		tearDown("JAR file systems") { closeOnceUnread(detachAll(), fileManagersClosed) }
		compilerLifecycle = CompilerLifecycle.SHUTDOWN
		// After the javac teardown, so a reset still running when shutdown was called cannot refill it;
		// the listings would otherwise outlive the project.
		tearDown("JAR listings") { JarListingCache.SHARED.clear() }
	}

	/**
	 * Closes JAR file systems already taken out of the cache once [fileManagersClosed] completes. A
	 * file manager whose compile is still running closes only when that compile ends
	 * ([IJavaCompilerSession.close]), and until then the compile reads class files through these;
	 * closing them at once failed it with a ClosedFileSystemException. The next project opens fresh
	 * ones meanwhile.
	 */
	private fun closeOnceUnread(
		fileSystems: List<CachedJarFileSystem>,
		fileManagersClosed: CompletableFuture<Void>,
	) {
		fileManagersClosed.whenComplete { _, _ -> closeAll(fileSystems) }
	}

	/**
	 * Runs one step of [shutdown]'s teardown, logging instead of throwing, so one failing step skips
	 * neither the others nor the rest of shutdown. Throwable: a reset that failed in javac's class
	 * initialization (see ensureProjectReset) leaves those classes unusable, and touching them again
	 * throws NoClassDefFoundError.
	 */
	private inline fun tearDown(
		what: String,
		step: () -> Unit,
	) {
		try {
			step()
		} catch (e: Throwable) {
			log.warn("Failed to tear down {} on shutdown", what, e)
		}
	}

	override fun connectClient(client: ILanguageClient?) {
		this.client = client
	}

	override suspend fun connectDebugClient(client: IDebugClient): DebugClientConnectionResult {
		if (JdwpOptions.JDWP_ENABLED) {
			log.info("Connecting to debug client: {}", client)
			return this.debugAdapter.connectDebugClient(client)
		}

		log.info("Not connecting to debug client. JDWP disabled.")
		return DebugClientConnectionResult.Success
	}

	override fun applySettings(settings: IServerSettings?) {
		this._settings = settings
	}

	override fun setupWithProject(workspace: Workspace) {
		// A sync can change the modules and their dependencies; the generated scope follows builds instead.
		val indexingServiceManager = ProjectManagerImpl.getInstance().indexingServiceManager
		for (serviceId in listOf(JvmLibraryIndexingService.ID, JvmModuleOutputIndexingService.ID)) {
			(indexingServiceManager.getService(serviceId) as? JarIndexingService)?.refresh()
		}

		/*
		 * Closing a project nulls ProjectManagerImpl's indexing service manager and a later
		 * access recreates it, so the collector is restarted here against whichever instance is
		 * current rather than assumed to still be the one it was started against.
		 */
		indexingStateCollectorJob?.cancel()
		indexingStateCollectorJob =
			serverScope.launch {
				collectIndexingPassResets(indexingServiceManager.finishedPasses) {
					loader.currentSession()?.onIndexingFinished()
				}
			}

		// Deferred to ensureProjectReset(), run on the first real .java-file interaction instead
		// of here -- this method runs for every project open regardless of language
		// (DefaultLanguageServerRegistry dispatches to all registered servers unconditionally),
		// and loading the javac carrier eagerly here would defeat the point of isolating it
		// (ADFA-5052, extended by ADFA-5053).
		compilerLifecycleLock.withLock {
			// SHUTDOWN is terminal. A server whose javac state has been destroyed does not come
			// back because a project happened to open afterwards; reviving it here would rebuild
			// compilers nothing is going to shut down again (found in review).
			if (shutdownRequested) {
				log.debug("setupWithProject() ignored: this server has been shut down.")
				return
			}
			pendingWorkspace = workspace
			// Leave RESETTING alone: ensureProjectReset()'s own finally block re-checks
			// pendingWorkspace once it re-acquires the lock, so a project switch mid-reset is
			// picked up as another PENDING round rather than raced here.
			if (compilerLifecycle != CompilerLifecycle.RESETTING) {
				compilerLifecycle = CompilerLifecycle.PENDING
			}
		}

		// Re-armed here, not in ensureProjectReset(). A .java tab restored from the tab cache
		// opens before the Gradle sync posts this event, and AnalyzeTimer fires once: that shot lands
		// while pendingWorkspace is still null, finds no module, and returns NO_UPDATE. Without this
		// the restored file then shows no diagnostics until the user types. Arming the timer builds
		// no javac -- analyze() is gated on isJavaFile and now on the lifecycle too.
		startOrRestartAnalyzeTimer()
	}

	/**
	 * Runs the javac-specific project reset deferred by [setupWithProject], for the most
	 * recently opened project, the first time a real Java file is actually interacted with --
	 * extracting and `DexClassLoader`-loading the carrier APK if this is the first interaction
	 * of the whole session. No-ops if already up to date. Blocks concurrent callers (and
	 * [shutdown]'s teardown) for the entire reset, not just the decision to run one.
	 *
	 * @return The session to use, or null before a project is set up and once [shutdown] has run.
	 */
	private fun ensureProjectReset(): IJavaCompilerSession? =
		compilerLifecycleLock.withLock {
			// SHUTDOWN is terminal, and a deferred teardown may still be waiting for this lock.
			if (shutdownRequested) return@withLock null
			// PENDING is the only state a reset starts from.
			if (compilerLifecycle != CompilerLifecycle.PENDING) return@withLock loader.currentSession()
			val workspace = pendingWorkspace ?: return@withLock loader.currentSession()
			awaitPriorTeardown()
			pendingWorkspace = null
			compilerLifecycle = CompilerLifecycle.RESETTING

			val session: IJavaCompilerSession
			try {
				session = loader.getOrCreateSession()
				session.resetProject(workspace)
				if (!codeActionsRegistered) {
					session.registerCodeActions()
					codeActionsRegistered = true
				}
				// No re-arm here: setupWithProject() and onContentChange() arm the timer, and the analysis
				// that usually runs this reset is the one a re-arm would schedule. Re-arming started a
				// second analysis 400 ms into the first one's javac start, and the two raced on the
				// module's shared JavacFileManager (ConcurrentModificationException, ADFA-5052).
			} catch (e: Throwable) {
				// Throwable, not Exception: failures at the DexClassLoader boundary and in javac's
				// class-init are Errors (IllegalAccessError, NoClassDefFoundError,
				// ExceptionInInitializerError, OutOfMemoryError). Catching only Exception left
				// compilerLifecycle stuck at RESETTING with the workspace already discarded, so
				// every later reset returned early and Java support stayed dead for the session.
				//
				// Re-queue the workspace so the next real .java-file interaction retries the
				// reset, instead of a half-destroyed/half-rebuilt state being silently claimed as
				// INITIALIZED (pendingWorkspace is already null by this point).
				log.warn("Failed to reset javac project state; will retry on next interaction", e)
				pendingWorkspace = workspace
				compilerLifecycle = CompilerLifecycle.PENDING
				throw e
			}

			// A newer setupWithProject() may have queued another workspace while we were
			// resetting (see the RESETTING guard above); if so, go back to PENDING instead of
			// claiming INITIALIZED for a project we didn't actually reset for.
			compilerLifecycle =
				if (pendingWorkspace != null) {
					CompilerLifecycle.PENDING
				} else {
					CompilerLifecycle.INITIALIZED
				}

			session
		}

	/**
	 * Like [ensureProjectReset], but gives a session also before a project is set up, which never happens
	 * when a sync fails. A Java file can still be formatted, completed and looked up in then,
	 * without the project's classes.
	 */
	private fun sessionEvenWithoutProject(): IJavaCompilerSession? =
		compilerLifecycleLock.withLock {
			ensureProjectReset()?.let { return@withLock it }
			if (shutdownRequested) return@withLock null
			awaitPriorTeardown()
			loader.getOrCreateSession()
		}

	// Not our own, which waits for the lock that the caller holds: a shutdown() since the caller's check
	// sets teardown before lastTeardown.
	private fun awaitPriorTeardown() {
		val priorTeardown = lastTeardown
		if (priorTeardown !== teardown) priorTeardown.join()
	}

	// complete() and formatCode() aren't suspend (fixed by the ILanguageServer contract), so --
	// like onContentChange() below -- they can hold compilerLifecycleLock across both
	// ensureProjectReset() and the actual use of the session it returns: releasing the lock in
	// between would let a concurrent reset destroy() the session's compilers right after this
	// thread resolved it but before it's used.
	override fun complete(params: CompletionParams?): CompletionResult {
		if (params == null || !settings.completionsEnabled() || isOutsideSelectedVariant(params.file)) {
			return CompletionResult.EMPTY
		}
		return compilerLifecycleLock.withLock {
			sessionEvenWithoutProject()?.complete(params) ?: CompletionResult.EMPTY
		}
	}

	// findReferences/findDefinition/expandSelection/signatureHelp/analyze are suspend (also
	// fixed by the contract), so they can't use the same withLock pattern: the Kotlin compiler
	// rejects a suspension point inside a Lock-based critical section outright (risk of blocking
	// a thread pool while suspended), regardless of whether the call actually suspends. The
	// residual window between ensureProjectReset() and use is narrower than it looks, though:
	// JavaCompilerProvider.forModule()/destroy() (what getCompiler() and resetProject() actually
	// touch) are already mutually `synchronized`, so a concurrent reset can't corrupt the
	// provider map underneath a call started here -- it can only race the destruction of the one
	// JavaCompilerService instance already in use, a narrower, pre-existing hazard (predates
	// ADFA-5053) left as-is rather than papered over with a lock the compiler won't allow anyway.
	override suspend fun findReferences(params: ReferenceParams): ReferenceResult {
		if (!settings.referencesEnabled() || isOutsideSelectedVariant(params.file)) {
			return ReferenceResult(emptyList())
		}
		return sessionEvenWithoutProject()?.findReferences(params) ?: ReferenceResult(emptyList())
	}

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult {
		if (!settings.definitionsEnabled() || isOutsideSelectedVariant(params.file)) {
			return DefinitionResult(emptyList())
		}
		return sessionEvenWithoutProject()?.findDefinition(params) ?: DefinitionResult(emptyList())
	}

	override suspend fun expandSelection(params: ExpandSelectionParams): Range {
		if (!settings.smartSelectionsEnabled()) {
			return params.selection
		}
		return sessionEvenWithoutProject()?.expandSelection(params) ?: params.selection
	}

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp {
		if (!settings.signatureHelpEnabled() || isOutsideSelectedVariant(params.file)) {
			return SignatureHelp(emptyList(), -1, -1)
		}
		return sessionEvenWithoutProject()?.signatureHelp(params) ?: SignatureHelp(emptyList(), -1, -1)
	}

	override suspend fun analyze(file: Path): DiagnosticResult {
		if (!settings.diagnosticsEnabled() || !DocumentUtils.isJavaFile(file)) {
			return DiagnosticResult.NO_UPDATE
		}

		// analyze() is often the first real .java-file interaction in a session (auto-triggered
		// on file open, ahead of any completion request) -- without this gate, the javac carrier
		// (and the R.jar/file-manager caches its reset clears) would never load for this project,
		// and diagnostics could resolve against a stale previous project's classpath.
		val session =
			try {
				ensureProjectReset() ?: return DiagnosticResult.NO_UPDATE
			} catch (e: CancellationException) {
				throw e
			} catch (e: Throwable) {
				// analyzeSelected() launches this with no exception handler, so a rethrow would reach the
				// app's crash handler. ensureProjectReset() logged it and re-queued the workspace; the next
				// .java interaction (an edit, a file open or a sync re-arms analysis) retries it.
				log.warn("Project reset failed; skipping this analysis")
				return DiagnosticResult.NO_UPDATE
			}

		return if (!settings.codeAnalysisEnabled()) {
			DiagnosticResult.NO_UPDATE
		} else {
			session.analyze(file)
		}
	}

	override fun formatCode(params: FormatCodeParams?): CodeFormatResult =
		compilerLifecycleLock.withLock {
			sessionEvenWithoutProject()?.formatCode(params) ?: CodeFormatResult.NONE
		}

	override fun handleFailure(failure: LSPFailure?): Boolean =
		when (failure!!.type) {
			FailureType.COMPLETION -> loader.currentSession()?.handleCompletionFailure(failure.error) ?: true
		}

	/** For [JavaDebugAdapter]'s source-location resolution -- null if the carrier hasn't loaded yet. */
	internal fun currentCompilerSession(): IJavaCompilerSession? = loader.currentSession()

	/** Whether [file] is in a module but not compiled by its selected variant, so it gets no analysis. */
	private fun isOutsideSelectedVariant(file: Path): Boolean =
		ProjectManagerImpl.getInstance().workspace?.isOutsideSelectedVariant(file) == true

	private fun startOrRestartAnalyzeTimer() {
		if (VMUtils.isJvm) {
			return
		}
		if (!timer.isStarted) {
			timer.start()
		} else {
			timer.restart()
		}
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onContentChange(event: DocumentChangeEvent) {
		if (!DocumentUtils.isJavaFile(event.changedFile)) {
			return
		}

		// Held across the reset *and* the actual onContentChange call (ReentrantLock is
		// reentrant, so ensureProjectReset()'s own withLock nests fine): otherwise a concurrent
		// reset for a newer project could destroy() the session's compilers in the gap between
		// this thread's reset finishing and its use.
		compilerLifecycleLock.withLock {
			// A document change after shutdown has no compiler to tell, and must not re-arm the timer.
			if (shutdownRequested) {
				return
			}
			ensureProjectReset()?.onContentChange(event)
		}
		startOrRestartAnalyzeTimer()
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onFileSelected(event: DocumentSelectedEvent) {
		selectedFile = event.selectedFile
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onFileOpened(event: DocumentOpenEvent) {
		selectedFile = event.openedFile
		startOrRestartAnalyzeTimer()
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onFileClosed(event: DocumentCloseEvent) {
		loader.currentSession()?.onFileClosed(event.closedFile)

		if (getActiveDocumentCount() == 0) {
			selectedFile = null
			timer.cancel()
		}
	}

	private fun analyzeSelected() {
		val file = selectedFile ?: return
		if (client == null) return

		if (!Files.exists(file)) return

		CoroutineScope(Dispatchers.Default).launch {
			val result = analyze(selectedFile!!)
			withContext(Dispatchers.Main) {
				client?.publishDiagnostics(result)
			}
		}
	}
}

/**
 * Collects [finishedPasses], invoking [onIndexingFinished] every time it changes, which is every
 * time at least one indexing pass has finished.
 *
 * A cached completion computed before or while a pass ran can be missing symbols the index has
 * since gained, so the cache must be dropped when a pass finishes, not on every intermediate
 * progress update. The count is collected rather than the indexing state because the state is
 * conflated: a short pass, such as the one after a build, can start and finish between two
 * collections and leave no trace in it.
 */
internal suspend fun collectIndexingPassResets(
	finishedPasses: StateFlow<Long>,
	onIndexingFinished: () -> Unit,
) {
	var seen = finishedPasses.value
	finishedPasses.collect { current ->
		if (current != seen) {
			seen = current
			onIndexingFinished()
		}
	}
}
