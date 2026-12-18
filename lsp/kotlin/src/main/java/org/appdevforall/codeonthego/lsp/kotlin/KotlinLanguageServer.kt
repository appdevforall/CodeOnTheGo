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

package org.appdevforall.codeonthego.lsp.kotlin

import com.itsaky.androidide.zipfs2.listing.JarListingCache
import io.sentry.Sentry
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.eventbus.events.BuildCompletedEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSaveEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileContentChangedEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileCreationEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileDeletionEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.indexing.IndexWriteSettings
import org.appdevforall.codeonthego.indexing.jvm.JvmLibraryIndexingService
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KT_SOURCE_FILE_INDEX_KEY
import org.appdevforall.codeonthego.indexing.jvm.KT_SOURCE_FILE_META_INDEX_KEY
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.api.IServerSettings
import org.appdevforall.codeonthego.lsp.kotlin.compiler.CompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.compiler.Compiler
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinProjectModel
import org.appdevforall.codeonthego.lsp.kotlin.compiler.kotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.completion.KotlinSnippetRepository
import org.appdevforall.codeonthego.lsp.kotlin.completion.codeComplete
import org.appdevforall.codeonthego.lsp.kotlin.format.KotlinCodeFormatter
import org.appdevforall.codeonthego.lsp.kotlin.navigation.findDefinitionAt
import org.appdevforall.codeonthego.lsp.kotlin.navigation.findUsagesAt
import org.appdevforall.codeonthego.lsp.kotlin.signaturehelp.doSignatureHelp
import org.appdevforall.codeonthego.lsp.models.CodeFormatResult
import org.appdevforall.codeonthego.lsp.models.CompletionParams
import org.appdevforall.codeonthego.lsp.models.CompletionResult
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.lsp.models.FormatCodeParams
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.lsp.util.LSPEditorActions
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.FileManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.sqlite.CoGoSQLite
import org.appdevforall.codeonthego.tasks.createJobCancelChecker
import org.appdevforall.codeonthego.utils.DocumentUtils
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.ifNotEmpty
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.extension

/** The Kotlin source indexes' files under our SQLite (ADFA-7451) end with this; Android's wrote them without it. */
private const val REQUERY_DB_SUFFIX = "-requery"

class KotlinLanguageServer : ILanguageServer {
	/** Volatile: read by the session worker when it publishes a compiler, written by [connectClient]. */
	@Volatile
	private var _client: ILanguageClient? = null
	private var _settings: IServerSettings? = null

	/*
	 * A rebuild can close the compiler a file-event launch is still working on, so a failure there is
	 * logged, not left to crash the app.
	 */
	private val scope =
		CoroutineScope(
			SupervisorJob() + CoroutineName(KotlinLanguageServer::class.simpleName!!) +
				CoroutineExceptionHandler { _, t -> logger.warn("Uncaught exception in Kotlin language server coroutine", t) },
		)
	private val session = CompilerSession(scope, ProjectCompilerLifecycle())
	private val compiler: Compiler?
		get() = session.current

	override val serverId: String = SERVER_ID

	/**
	 * True for `.kt` only. A `.kts` script is served by this language server but compiles to no
	 * class the debuggee loads, so a breakpoint in one could be drawn and persisted and would then
	 * never bind.
	 */
	override fun supportsDebugging(file: Path): Boolean = file.extension == KOTLIN_SOURCE_EXTENSION

	override val client: ILanguageClient?
		get() = _client

	val settings: IServerSettings
		get() = _settings ?: KotlinServerSettings.getInstance().also { _settings = it }

	companion object {
		const val SERVER_ID = "ide.lsp.kotlin"
		const val KOTLIN_SOURCE_EXTENSION = "kt"
		const val KOTLIN_SCRIPT_EXTENSION = "kts"
		private val logger = LoggerFactory.getLogger(KotlinLanguageServer::class.java)

		/**
		 * Runs every Compiler.close(), which blocks draining workers and is reached from the editor's
		 * project teardown in ProjectHandlerActivity.onPause, on the main thread. One thread serializes closes; the next
		 * build waits so a new compiler never starts while the previous one is still disposing.
		 */
		private val closeExecutor =
			Executors.newSingleThreadExecutor { Thread(it, "KotlinLspClose").apply { isDaemon = true } }

		@Volatile
		private var pendingClose: Future<*>? = null

		/** A blocking close cannot be interrupted, so the next setup waits at most this long. */
		private const val PENDING_CLOSE_WAIT_SECONDS = 30L

		/** Returns false if the previous compiler is still disposing after the wait. */
		private fun awaitPendingClose(): Boolean {
			try {
				pendingClose?.get(PENDING_CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)
			} catch (e: TimeoutException) {
				logger.error("Previous Kotlin compiler close still running after {}s", PENDING_CLOSE_WAIT_SECONDS)
				return false
			} catch (e: InterruptedException) {
				// The close may still be running; skip setup so a later sync retries.
				Thread.currentThread().interrupt()
				logger.warn("Interrupted while waiting for the previous Kotlin compiler close")
				return false
			} catch (e: Exception) {
				// The close task catches Throwable, so this is cancellation only.
				logger.warn("Previous Kotlin compiler close failed", e)
			}
			return true
		}

		private fun closeInBackground(compiler: Compiler) {
			pendingClose =
				closeExecutor.submit {
					try {
						compiler.close()
					} catch (e: Throwable) {
						// Throwable: an Error (e.g. "Project is already disposed") left in the Future
						// would otherwise be rethrown by every later setup.
						logger.error("Failed to close the Kotlin compiler", e)
					}
				}
		}
	}

	init {
		applySettings(KotlinServerSettings.getInstance())

		if (!EventBus.getDefault().isRegistered(this)) {
			EventBus.getDefault().register(this)
		}
	}

	override fun shutdown() {
		EventBus.getDefault().unregister(this)
		session.shutdown()
		scope.cancel("LSP is being shut down")
		// Drops the VFS handlers too, closing their JAR handles; the registry shuts every server down on project close.
		JarListingCache.SHARED.clear()
	}

	override fun connectClient(client: ILanguageClient?) {
		this._client = client
		this.compiler?.updateLanguageClient(client)
	}

	/**
	 * A request on a .kt file starts the compiler a Java-only project skipped at open. A .kts file does
	 * not: most Java projects have a build.gradle.kts.
	 */
	private fun requireCompiler(file: Path) {
		if (file.extension == KOTLIN_SOURCE_EXTENSION) session.demand()
	}

	/** Returns the [CompilationEnvironment] responsible for [file], or null if the compiler is not ready. */
	internal fun compilationEnvironmentFor(file: Path): CompilationEnvironment? = compiler?.compilationEnvironmentFor(file)

	override fun applySettings(settings: IServerSettings?) {
		this._settings = settings
	}

	/** Queues a project update; the analysis session is kept or rebuilt off the caller's thread. */
	override fun setupWithProject(workspace: Workspace) {
		logger.info("setupWithProject called")
		LSPEditorActions.ensureActionsMenuRegistered(KotlinCodeActionsMenu)
		session.submit(workspace)
	}

	private inner class ProjectCompilerLifecycle : CompilerLifecycle<Compiler> {
		override fun currentManager() = ProjectManagerImpl.getInstance().indexingServiceManager

		override fun prepare(
			workspace: Workspace,
			manager: IndexingServiceManager,
		) {
			val context = BaseApplication.baseInstance
			val indexingRegistry = manager.registry

			// Once per project: replacing them would close the instances a live session reads.
			indexingRegistry.registerIfAbsent(KT_SOURCE_FILE_INDEX_KEY) {
				// ADFA-7451: the file Android's SQLite wrote goes, so the index rebuilds under ours
				CoGoSQLite.deleteAndroidSQLiteFile(context, KT_SOURCE_FILE_INDEX_KEY.name)
				JvmSymbolIndex.createSqliteIndex(
					context = context,
					dbName = KT_SOURCE_FILE_INDEX_KEY.name + REQUERY_DB_SUFFIX,
					indexName = KT_SOURCE_FILE_INDEX_KEY.name,
					lifetime = indexingRegistry.lifetime,
					// Nothing optimizes this index, so BULK's log would grow to about 40 MB.
					writeSettings = IndexWriteSettings(),
				)
			}
			indexingRegistry.registerIfAbsent(KT_SOURCE_FILE_META_INDEX_KEY) {
				CoGoSQLite.deleteAndroidSQLiteFile(context, KT_SOURCE_FILE_META_INDEX_KEY.name)
				KtFileMetadataIndex.sqliteBacked(
					context = context,
					dbName = KT_SOURCE_FILE_META_INDEX_KEY.name + REQUERY_DB_SUFFIX,
					lifetime = indexingRegistry.lifetime,
				)
			}

			val jvmLibraryIndexingService =
				manager.getService(JvmLibraryIndexingService.ID) as? JvmLibraryIndexingService?
			jvmLibraryIndexingService?.refresh()
		}

		override fun layoutOf(workspace: Workspace) = workspace.kotlinModuleLayout()

		override fun hasKotlinSources(layout: KotlinModuleLayout) =
			layout.modules.any { module -> module.sourceRoots.any { containsKotlinSource(it) } }

		/*
		 * The previous compiler, and on a project switch the previous project's SQLite indexes, must be
		 * closed before a new compiler opens them.
		 */
		override fun awaitClosed() = awaitPendingClose() && runBlocking { IndexingServiceManager.awaitPendingClose() }

		override fun build(
			workspace: Workspace,
			layout: KotlinModuleLayout,
			manager: IndexingServiceManager,
		): Compiler {
			logger.info("Creating analysis session")

			val jvmTarget =
				JvmTarget.fromString(IJdkDistributionProvider.DEFAULT_JAVA_VERSION)
					?: JvmTarget.JVM_21

			val model = KotlinProjectModel(manager.registry)
			model.update(workspace, JvmPlatforms.jvmPlatformByTargetVersion(jvmTarget))

			return Compiler(
				layout = layout,
				projectModel = model,
				intellijPluginRoot = Paths.get(BaseApplication.baseInstance.applicationInfo.sourceDir),
				jdkHome = Environment.JAVA_HOME.toPath(),
				jdkRelease = IJdkDistributionProvider.DEFAULT_JAVA_RELEASE,
				languageVersion = LanguageVersion.LATEST_STABLE,
			)
		}

		override fun close(compiler: Compiler) = closeInBackground(compiler)

		override fun onReady(
			workspace: Workspace,
			compiler: Compiler,
		) {
			compiler.updateLanguageClient(client)

			// Already open files get no open event.
			FileManager.activeDocuments.ifNotEmpty {
				forEach { document ->
					compiler
						.compilationEnvironmentFor(document.file)
						?.openFileIfNeeded(document.file)
				}
			}

			KotlinSnippetRepository.init()
			logger.info("Kotlin project initialized")
		}
	}

	override fun complete(params: CompletionParams?): CompletionResult {
		if (params == null) {
			logger.warn("Cannot complete for null params")
			return CompletionResult.EMPTY
		}

		logger.debug("complete(position={}, file={})", params.position, params.file)
		requireCompiler(params.file)
		return compiler
			?.compilationEnvironmentFor(params.file)
			?.let { context(it) { codeComplete(params) } }
			?: CompletionResult.EMPTY
	}

	override suspend fun findReferences(params: ReferenceParams): ReferenceResult {
		if (!settings.referencesEnabled()) {
			return ReferenceResult.empty()
		}

		if (!DocumentUtils.isKotlinFile(params.file)) {
			return ReferenceResult.empty()
		}

		logger.debug("findReferences(position={}, file={})", params.position, params.file)
		requireCompiler(params.file)
		return compiler
			?.compilationEnvironmentFor(params.file)
			?.let { context(it) { findUsagesAt(params) } }
			?: ReferenceResult.empty()
	}

	override suspend fun findDefinition(params: DefinitionParams): DefinitionResult {
		if (!settings.definitionsEnabled()) {
			return DefinitionResult.empty()
		}

		if (!DocumentUtils.isKotlinFile(params.file)) {
			return DefinitionResult.empty()
		}

		logger.debug("findDefinition(position={}, file={})", params.position, params.file)
		requireCompiler(params.file)
		return compiler
			?.compilationEnvironmentFor(params.file)
			?.let { context(it) { findDefinitionAt(params) } }
			?: DefinitionResult.empty()
	}

	override suspend fun expandSelection(params: ExpandSelectionParams): Range = params.selection

	override fun formatCode(params: FormatCodeParams?): CodeFormatResult = KotlinCodeFormatter.format(requireNotNull(params).content)

	override suspend fun signatureHelp(params: SignatureHelpParams): SignatureHelp {
		if (!settings.signatureHelpEnabled()) {
			return SignatureHelp.empty()
		}

		if (!DocumentUtils.isKotlinFile(params.file)) {
			return SignatureHelp.empty()
		}

		logger.debug("signatureHelp(position={}, file={})", params.position, params.file)
		requireCompiler(params.file)
		return compiler
			?.compilationEnvironmentFor(params.file)
			?.let { context(it) { doSignatureHelp(params) } }
			?: SignatureHelp.empty()
	}

	override suspend fun analyze(file: Path): DiagnosticResult {
		logger.debug("analyze(file={})", file)

		if (!settings.diagnosticsEnabled() || !settings.codeAnalysisEnabled()) {
			logger.debug(
				"analyze() skipped: diagnosticsEnabled={}, codeAnalysisEnabled={}",
				settings.diagnosticsEnabled(),
				settings.codeAnalysisEnabled(),
			)
			return DiagnosticResult.NO_UPDATE
		}

		if (!DocumentUtils.isKotlinFile(file)) {
			logger.debug("analyze() skipped: not a Kotlin file")
			return DiagnosticResult.NO_UPDATE
		}

		requireCompiler(file)

		// Outside the selected variant: clear what an earlier variant reported, analyze nothing.
		if (ProjectManagerImpl.getInstance().workspace?.isOutsideSelectedVariant(file) == true) {
			return DiagnosticResult(file, ArrayList())
		}

		return compiler
			?.compilationEnvironmentForKotlinPath(file)
			?.diagnosticsFor(file, createJobCancelChecker())
			?: DiagnosticResult.NO_UPDATE
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onDocumentOpen(event: DocumentOpenEvent) {
		if (!DocumentUtils.isKotlinFile(event.openedFile)) {
			return
		}

		requireCompiler(event.openedFile)
		compiler
			?.compilationEnvironmentFor(event.openedFile)
			?.onFileOpen(event.openedFile)
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onDocumentChange(event: DocumentChangeEvent) {
		if (!DocumentUtils.isKotlinFile(event.changedFile)) {
			return
		}

		compiler
			?.compilationEnvironmentFor(event.changedFile)
			?.onFileContentChanged(event.changedFile)
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onDocumentClose(event: DocumentCloseEvent) {
		if (!DocumentUtils.isKotlinFile(event.closedFile)) {
			return
		}

		compiler
			?.compilationEnvironmentFor(event.closedFile)
			?.onFileClosed(event.closedFile)
	}

	@Subscribe(threadMode = ThreadMode.ASYNC)
	@Suppress("unused")
	fun onDocumentSaved(event: DocumentSaveEvent) {
		if (!DocumentUtils.isKotlinFile(event.savedFile)) {
			return
		}

		compiler
			?.compilationEnvironmentFor(event.savedFile)
			?.onFileSaved(event.savedFile)
	}

	@Subscribe
	@Suppress("unused")
	fun onBuildCompleted(event: BuildCompletedEvent) {
		Sentry.addBreadcrumb("onBuildCompleted: result=${event.result}")
		compiler?.refreshSources()
	}

	@Subscribe
	@Suppress("unused")
	fun onFileCreated(event: FileCreationEvent) {
		val path = event.file.toPath()
		if (!DocumentUtils.isKotlinFile(path)) {
			return
		}

		scope.launch {
			runCatching { compiler?.compilationEnvironmentFor(path) }
				.getOrNull()
				?.onFileCreated(path)
		}
	}

	@Subscribe
	@Suppress("unused")
	fun onFileContentChanged(event: FileContentChangedEvent) {
		val path = event.file.toPath()
		if (!DocumentUtils.isKotlinFile(path)) {
			return
		}

		scope.launch {
			runCatching { compiler?.compilationEnvironmentFor(path) }
				.getOrNull()
				?.onFileChangedOnDisk(path)
		}
	}

	@Subscribe
	@Suppress("unused")
	fun onFileDeleted(event: FileDeletionEvent) {
		val path = event.file.toPath()
		// The file is already gone, so only its extension can say it was Kotlin.
		if (!DocumentUtils.hasKotlinExtension(path)) {
			return
		}

		scope.launch {
			runCatching { compiler?.compilationEnvironmentForKotlinPath(path) }
				.getOrNull()
				?.onFileRemoved(path)
		}
	}

	@Subscribe
	@Suppress("unused")
	fun onFileRenamed(event: FileRenameEvent) {
		val fromPath = event.file.toPath()
		val toPath = event.newFile.toPath()

		scope.launch {
			// One read: a rebuild can swap the compiler between two reads of the property.
			val compiler = compiler ?: return@launch
			// The old path no longer exists, so only its extension can say it was Kotlin.
			val oldIsKotlinFile = DocumentUtils.hasKotlinExtension(fromPath)
			val newIsKotlinFile = DocumentUtils.isKotlinFile(toPath)

			if (!oldIsKotlinFile && newIsKotlinFile) {
				// only the new file is a Kotlin file
				// so just submit it for indexing
				compiler
					.compilationEnvironmentFor(toPath)
					?.onFileCreated(toPath)
				return@launch
			}

			if (oldIsKotlinFile && !newIsKotlinFile) {
				// only the old file was a Kotlin file
				// so just remove it from the index
				compiler
					.compilationEnvironmentForKotlinPath(fromPath)
					?.onFileRemoved(fromPath)
				return@launch
			}

			// Path-based, so a .kts side yields no environment instead of the kind-based overload's throw.
			val fromEnv = runCatching { compiler.compilationEnvironmentForKotlinPath(fromPath) }.getOrNull()
			val toEnv = runCatching { compiler.compilationEnvironmentForKotlinPath(toPath) }.getOrNull()

			if (fromEnv != null && fromEnv == toEnv) {
				// file was renamed within the same compilation environment
				toEnv.onFileMoved(fromPath, toPath)
				return@launch
			}

			// file may have been moved from one compilation environment to another
			// remove from old env's index
			// and submit to the new env for indexing
			fromEnv?.onFileRemoved(fromPath)
			toEnv?.onFileCreated(toPath)
		}
	}
}
