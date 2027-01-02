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

import androidx.annotation.RestrictTo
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
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider.detachForPaths
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.api.IServerSettings
import org.appdevforall.codeonthego.lsp.debug.DebugClientConnectionResult
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.internal.model.CachedCompletion
import org.appdevforall.codeonthego.lsp.java.actions.JavaCodeActionsMenu
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService
import org.appdevforall.codeonthego.lsp.java.compiler.SourceFileManager
import org.appdevforall.codeonthego.lsp.java.debug.JavaDebugAdapter
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.lsp.java.models.JavaServerSettings
import org.appdevforall.codeonthego.lsp.java.providers.CodeFormatProvider
import org.appdevforall.codeonthego.lsp.java.providers.CompletionProvider
import org.appdevforall.codeonthego.lsp.java.providers.DefinitionProvider
import org.appdevforall.codeonthego.lsp.java.providers.JavaDiagnosticProvider
import org.appdevforall.codeonthego.lsp.java.providers.JavaSelectionProvider
import org.appdevforall.codeonthego.lsp.java.providers.ReferenceProvider
import org.appdevforall.codeonthego.lsp.java.providers.SignatureProvider
import org.appdevforall.codeonthego.lsp.java.providers.snippet.JavaSnippetRepository
import org.appdevforall.codeonthego.lsp.java.utils.AnalyzeTimer
import org.appdevforall.codeonthego.lsp.java.utils.CancelChecker.Companion.isCancelled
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
import org.appdevforall.codeonthego.lsp.util.LSPEditorActions
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.FileManager.getActiveDocumentCount
import org.appdevforall.codeonthego.projects.IProjectManager.Companion.getInstance
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.ModuleProject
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.function.Supplier
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException

class JavaLanguageServer : ILanguageServer {
	private val completionProvider: CompletionProvider = CompletionProvider()
	private val diagnosticProvider = JavaDiagnosticProvider()
	override var client: ILanguageClient? = null
		private set

	private var _settings: IServerSettings? = null
	private var selectedFile: Path? = null
	private val timer = AnalyzeTimer { analyzeSelected() }

	/**
	 * The last completion result, guarded against a reset racing its own store. Read from
	 * completion requests and reset from the indexing-state collector, so it crosses threads.
	 */
	private val completionCache = CompletionCacheGuard()

	private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private var indexingStateCollectorJob: Job? = null

	// Lifecycle of the javac-backed compiler state (NO_MODULE_COMPILER, SourceFileManager,
	// JavaCompilerProvider), which setupWithProject() defers instead of building eagerly
	// (ADFA-5052). All reads/writes of pendingWorkspace and compilerLifecycle go through
	// compilerLifecycleLock, held for the *entire* reset/shutdown, not just the decision to
	// run one -- otherwise a concurrent getCompiler()/onContentChange() could use a compiler
	// mid-teardown, or shutdown() could destroy state a reset is still rebuilding.
	private enum class CompilerLifecycle { PENDING, RESETTING, INITIALIZED, SHUTDOWN }

	private val compilerLifecycleLock = ReentrantLock()

	// Guarded by compilerLifecycleLock.
	private var pendingWorkspace: Workspace? = null
	private var compilerLifecycle = CompilerLifecycle.PENDING

	// Guarded by compilerLifecycleLock. Whether javac state may exist: set when a reset starts and
	// wherever a compiler can be built (getCompiler, onContentChange, analyze), since those can run
	// before setupWithProject() queues a reset. Not the same as INITIALIZED: a re-sync sets the
	// lifecycle back to PENDING while the previous project's compilers are still alive, and
	// shutdown() must tear those down too.
	private var javacUsed = false

	/**
	 * Whether javac state may exist, which is what decides [shutdown]'s javac teardown. Exposed for
	 * the same reason as [isShutDown]: the teardown itself has no other visible effect.
	 */
	@VisibleForTesting
	internal val hasUsedJavac: Boolean
		get() = compilerLifecycleLock.withLock { javacUsed }

	/** Whether this thread holds the lifecycle lock; lets a test see that a destroy runs under it. */
	@VisibleForTesting
	internal val holdsCompilerLifecycleLock: Boolean
		get() = compilerLifecycleLock.isHeldByCurrentThread

	/**
	 * Whether [shutdown] has run. Exposed because the lifecycle is otherwise unobservable from
	 * outside -- every path returns `NO_MODULE_COMPILER` for its own reasons, so a test cannot tell
	 * "refused because shut down" from "no module for this file" without it.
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

		// How long a main-thread lookup waits for the lifecycle lock: under three frames.
		private const val IF_READY_LOCK_WAIT_MS = 40L

		// The latest teardown that shutdown() deferred. The javac caches it clears are static, so the
		// next server's reset waits for it rather than have its new state cleared.
		@Volatile
		private var lastTeardown: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
	}

	// Code actions, the debugger and edit handlers get compilers from JavaCompilerProvider's static
	// lookups; this puts them through the same lifecycle as getCompiler(). Unlike getCompiler(), a
	// failed reset returns nothing instead of throwing: those callers have no failure handling.
	private val compilerLookupLifecycle =
		object : JavaCompilerProvider.Lifecycle {
			override fun <T> lookup(
				lookup: Supplier<T>,
				whenClosed: Supplier<T>,
			): T =
				compilerLifecycleLock.withLock {
					if (shutdownRequested) {
						return@withLock whenClosed.get()
					}
					javacUsed = true
					try {
						ensureProjectReset()
					} catch (e: CancellationException) {
						throw e
					} catch (e: Throwable) {
						// ensureProjectReset() logged it and re-queued the workspace.
						log.warn("Project reset failed; no compiler for this lookup")
						return@withLock whenClosed.get()
					}
					lookup.get()
				}

			override fun <T> lookupIfReady(
				lookup: Supplier<T>,
				whenNotReady: Supplier<T>,
			): T {
				if (shutdownRequested) {
					return whenNotReady.get()
				}
				// A short wait, not none: onContentChange() holds the lock for microseconds on every
				// keystroke, including the one a completion's own text makes just before this runs.
				// A reset or a first compiler build holds it far longer.
				val locked =
					try {
						compilerLifecycleLock.tryLock(IF_READY_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)
					} catch (e: InterruptedException) {
						Thread.currentThread().interrupt()
						false
					}
				if (!locked) {
					return whenNotReady.get()
				}
				try {
					val resetPending = compilerLifecycle == CompilerLifecycle.PENDING && pendingWorkspace != null
					if (shutdownRequested ||
						compilerLifecycle == CompilerLifecycle.RESETTING ||
						resetPending
					) {
						return whenNotReady.get()
					}
					javacUsed = true
					return lookup.get()
				} finally {
					compilerLifecycleLock.unlock()
				}
			}
		}

	init {
		applySettings(JavaServerSettings.getInstance())
		JavaCompilerProvider.setLifecycle(compilerLookupLifecycle)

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
		if (javacUsed) {
			tearDown("javac compilers") { JavaCompilerProvider.getInstance().destroy() }
			tearDown("source file managers") { fileManagersClosed = SourceFileManager.clearCache() }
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
	 * (SourceFileManager.clearCache()), and until then the compile reads class files through these;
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
		LSPEditorActions.ensureActionsMenuRegistered(JavaCodeActionsMenu)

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
					completionCache.reset()
				}
			}

		// Deferred to ensureProjectReset(), run on the first real .java-file interaction instead
		// of here -- this method runs for every project open regardless of language
		// (DefaultLanguageServerRegistry dispatches to all registered servers unconditionally),
		// and JavaCompilerService.NO_MODULE_COMPILER / SourceFileManager.NO_MODULE eagerly
		// construct real javac machinery plus a full android.jar scan at class-init, merely by
		// being referenced (ADFA-5052, mirrors ADFA-5010's KotlinLanguageServer fix).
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
	 * recently opened project, the first time a real Java file is actually interacted with.
	 * No-ops if already up to date. Blocks concurrent callers (and [shutdown]) for the entire
	 * reset, not just the decision to run one.
	 */
	private fun ensureProjectReset() {
		compilerLifecycleLock.withLock {
			// PENDING is the only state a reset starts from; SHUTDOWN in particular is terminal.
			if (compilerLifecycle != CompilerLifecycle.PENDING || shutdownRequested) return
			val workspace = pendingWorkspace ?: return
			// Not our own, which waits for this lock: a shutdown() since the check above sets teardown
			// before lastTeardown.
			val priorTeardown = lastTeardown
			if (priorTeardown !== teardown) priorTeardown.join()
			pendingWorkspace = null
			compilerLifecycle = CompilerLifecycle.RESETTING
			// Set before the reset runs: a reset that fails partway may still have built compilers.
			javacUsed = true

			try {
				// Once we have project initialized
				// Destory the NO_MODULE_COMPILER instance
				JavaCompilerService.NO_MODULE_COMPILER.destroy()

				// Clear cached file managers
				val fileManagersClosed = SourceFileManager.clearCache()

				// Clear cached JAR file system for R.jar
				// Using the cached instance will result in completions not being updated for updated resources
				// TODO Clearing caches for JAR files ending with '/R.jar' is probably not a good idea
				//    Maybe this could be improved by using data from the AndroidModule project model
				// With them go the superseded file systems, which the managers closed above may hold.
				closeOnceUnread(detachForPaths { path: String -> path.endsWith("/R.jar") }, fileManagersClosed)

				// Clear cached module-specific compilers
				JavaCompilerProvider.getInstance().destroy()

				// Cache classpath locations
				for (subModule in workspace.subProjects) {
					if (subModule !is ModuleProject || subModule.path == workspace.rootProject.path) {
						continue
					}
					SourceFileManager.forModule(subModule)
				}
				// No re-arm here: setupWithProject() and onContentChange() arm the timer, and the analysis
				// that usually runs this reset is the one a re-arm would schedule. Re-arming started a
				// second analysis 400 ms into the first one's javac start, and the two raced on the
				// module's shared JavacFileManager (ConcurrentModificationException, ADFA-5052).
			} catch (e: Throwable) {
				// Throwable, not Exception: the class-init this whole change defers is exactly what
				// fails as an Error -- OutOfMemoryError, or ExceptionInInitializerError /
				// NoClassDefFoundError out of the android.jar top-level scan. Catching only Exception
				// left compilerLifecycle stuck at RESETTING with the workspace already discarded, so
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
		}
	}

	override fun complete(params: CompletionParams?): CompletionResult {
		val compiler = getCompiler(params!!.file)
		if (!settings.completionsEnabled() || !completionProvider.canComplete(params.file) || isOutsideSelectedVariant(params.file)) {
			return CompletionResult.EMPTY
		}

		if (diagnosticProvider.isAnalyzing()) {
			log.warn("Cancelling source code analysis due to completion request")
			diagnosticProvider.cancel()
		}

		val generationAtStart = completionCache.currentGeneration()
		completionProvider.reset(
			compiler,
			settings,
			completionCache.cachedCompletion,
		) { candidate: CachedCompletion ->
			completionCache.store(candidate, generationAtStart)
		}

		return completionProvider.complete(params)
	}

	override suspend fun findReferences(params: ReferenceParams): ReferenceResult {
		val compiler = getCompiler(params.file)
		return if (!settings.referencesEnabled() || isOutsideSelectedVariant(params.file)) {
			ReferenceResult(emptyList())
		} else {
			ReferenceProvider(compiler, params.cancelChecker).findReferences(params)
		}
	}

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult {
		val compiler = getCompiler(params.file)
		return if (!settings.definitionsEnabled() || isOutsideSelectedVariant(params.file)) {
			DefinitionResult(emptyList())
		} else {
			DefinitionProvider(compiler, settings, params.cancelChecker).findDefinition(params)
		}
	}

	override suspend fun expandSelection(params: ExpandSelectionParams): Range {
		val compiler = getCompiler(params.file)
		return if (!settings.smartSelectionsEnabled()) {
			params.selection
		} else {
			JavaSelectionProvider(compiler).expandSelection(params)
		}
	}

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp {
		val compiler = getCompiler(params.file)
		return if (!settings.signatureHelpEnabled() || isOutsideSelectedVariant(params.file)) {
			SignatureHelp(emptyList(), -1, -1)
		} else {
			SignatureProvider(compiler, params.cancelChecker).signatureHelp(params)
		}
	}

	override suspend fun analyze(file: Path): DiagnosticResult {
		if (!settings.diagnosticsEnabled() || !DocumentUtils.isJavaFile(file)) {
			return DiagnosticResult.NO_UPDATE
		}

		// The third javac entry point, and the one that was missing this: diagnosticProvider.analyze()
		// constructs its own JavaCompilerService, so an analysis already in flight when shutdown()
		// lands would rebuild everything shutdown just destroyed -- and SHUTDOWN is terminal, so
		// nothing would ever tear it down again. Reachable: analyzeSelected() launches on
		// Dispatchers.Default and the timer callback cannot be recalled once dispatched.
		if (isShutDown) {
			return DiagnosticResult.NO_UPDATE
		}

		// diagnosticProvider.analyze() builds its own JavaCompilerService directly (bypassing
		// getCompiler()), and analysis is often the first real .java-file interaction in a
		// session (auto-triggered on file open, ahead of any completion request) -- without this,
		// the R.jar/file-manager caches this reset clears would never get cleared for this
		// project, and diagnostics could resolve against a stale previous project's classpath.
		try {
			ensureProjectReset()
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
			// diagnosticProvider builds its own JavaCompilerService, even with no project queued yet.
			compilerLifecycleLock.withLock { javacUsed = true }
			diagnosticProvider.analyze(file)
		}
	}

	override fun formatCode(params: FormatCodeParams?): CodeFormatResult = CodeFormatProvider(settings).format(params)

	override fun handleFailure(failure: LSPFailure?): Boolean {
		return when (failure!!.type) {
			FailureType.COMPLETION -> {
				if (isCancelled(failure.error)) {
					return true
				}
				// Under the lock, like every other destroy: getCompiler() and onContentChange() may be
				// using these compilers.
				compilerLifecycleLock.withLock { JavaCompilerProvider.getInstance().destroy() }
				true
			}
		}
	}

	/** Whether [file] is in a module but not compiled by its selected variant, so it gets no analysis. */
	private fun isOutsideSelectedVariant(file: Path): Boolean =
		ProjectManagerImpl.getInstance().workspace?.isOutsideSelectedVariant(file) == true

	@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
	fun getCompiler(file: Path?): JavaCompilerService {
		if (!DocumentUtils.isJavaFile(file)) {
			return JavaCompilerService.NO_MODULE_COMPILER
		}
		// Held across ensureProjectReset() *and* the provider lookup (ReentrantLock is
		// reentrant, so ensureProjectReset()'s own withLock nests fine): otherwise a concurrent
		// reset for a newer project could destroy() the provider's compilers in the gap between
		// this thread's reset finishing and its JavaCompilerProvider.get() call.
		return compilerLifecycleLock.withLock {
			// Nothing to hand out once the javac state is gone: NO_MODULE_COMPILER is the same
			// answer this returns for a non-Java file, and it does not resurrect what shutdown()
			// destroyed.
			if (shutdownRequested) {
				return@withLock JavaCompilerService.NO_MODULE_COMPILER
			}
			// Before the reset: with no project queued yet it returns at once, and a compiler is still
			// built below.
			javacUsed = true
			ensureProjectReset()
			val module =
				ProjectManagerImpl.getInstance().findModuleForFile(file!!)
					?: return@withLock JavaCompilerService.NO_MODULE_COMPILER
			JavaCompilerProvider.get(module, file)
		}
	}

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

		// See getCompiler(): held across the reset *and* the provider lookup/use so a concurrent
		// reset can't destroy() these compilers in between.
		compilerLifecycleLock.withLock {
			// A document change after shutdown has no compiler to tell, and must not rebuild one.
			if (shutdownRequested) {
				return
			}
			// See getCompiler(): a compiler is built below even when no project is queued yet.
			javacUsed = true
			ensureProjectReset()

			// TODO Find an alternative to efficiently update changeDelta in JavaCompilerService instance
			JavaCompilerService.NO_MODULE_COMPILER.onDocumentChange(event)
			val module =
				getInstance()
					.findModuleForFile(event.changedFile)
			val changedScope = module?.artifactScopeOf(event.changedFile)
			if (module != null && changedScope != null) {
				JavaCompilerProvider.getInstance().forModule(module, changedScope).onDocumentChange(event)
				// Scopes that compile against the changed one (tests against main or fixtures) are stale now.
				JavaCompilerProvider.getInstance().invalidateScopesSeeing(module, changedScope)
			}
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
		diagnosticProvider.clearTimestamp(event.closedFile)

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

/**
 * A completion cache guarded by a generation counter, so a reset that happens while a completion
 * is in flight cannot be clobbered by that completion's own (now-stale) result.
 *
 * [reset] bumps the generation before clearing the cache. [store] only takes effect if the
 * generation captured by [currentGeneration] at the start of that completion is still current;
 * [reset] and [store] are mutually exclusive, so there is no window in which a [store] can read
 * the pre-reset generation and still land after [reset] has cleared the cache.
 */
internal class CompletionCacheGuard {
	private val generation = AtomicLong(0)
	private val lock = Any()

	@Volatile
	var cachedCompletion: CachedCompletion = CachedCompletion.EMPTY
		private set

	/** The generation to capture at the start of a completion, for a later [store] call. */
	fun currentGeneration(): Long = generation.get()

	/** Caches [candidate], unless a [reset] has run since [capturedGeneration] was captured. */
	fun store(
		candidate: CachedCompletion,
		capturedGeneration: Long,
	) {
		synchronized(lock) {
			if (generation.get() == capturedGeneration) {
				cachedCompletion = candidate
			}
		}
	}

	/** Bumps the generation and drops the cache, so no in-flight [store] can land after this. */
	fun reset() {
		synchronized(lock) {
			generation.incrementAndGet()
			cachedCompletion = CachedCompletion.EMPTY
		}
	}
}
