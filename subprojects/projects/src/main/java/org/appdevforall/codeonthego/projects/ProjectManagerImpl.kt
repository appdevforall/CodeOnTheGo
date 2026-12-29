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

package org.appdevforall.codeonthego.projects

import androidx.annotation.RestrictTo
import androidx.annotation.VisibleForTesting
import com.google.auto.service.AutoService
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.eventbus.events.EventReceiver
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSaveEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileCreationEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileDeletionEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.eventbus.events.project.ProjectInitializedEvent
import org.appdevforall.codeonthego.indexing.service.IndexingServiceManager
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.memprof.Memprof
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.projects.R
import org.appdevforall.codeonthego.projects.api.AndroidModule
import org.appdevforall.codeonthego.projects.api.GradleProject
import org.appdevforall.codeonthego.projects.api.JavaModule
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.models.ArtifactScope
import org.appdevforall.codeonthego.projects.models.resDirs
import org.appdevforall.codeonthego.tasks.executeAsync
import org.appdevforall.codeonthego.tooling.api.IAndroidProject
import org.appdevforall.codeonthego.tooling.api.models.BuildVariantInfo
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper
import org.appdevforall.codeonthego.utils.DocumentUtils
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.withStopWatch
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.pathString

/**
 * Internal implementation of [IProjectManager].
 *
 * @author Akash Yadav
 */
@AutoService(IProjectManager::class)
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP_PREFIX)
class ProjectManagerImpl :
	IProjectManager,
	EventReceiver {
	private val indexingServiceManagerLock = Any()
	private var _indexingServiceManager: IndexingServiceManager? = null
	lateinit var projectPath: String

	/**
	 * The indexing service manager of the current project session, created on first access after
	 * construction or [destroy].
	 *
	 * Read from language-server worker threads as well as the main thread, so creation is guarded by
	 * a lock: two racing first reads must not each create, and leak, a manager.
	 */
	val indexingServiceManager: IndexingServiceManager
		get() =
			synchronized(indexingServiceManagerLock) {
				_indexingServiceManager ?: IndexingServiceManager().also { _indexingServiceManager = it }
			}

	/** The indexing service manager of the current project session, or null if none exists; never creates one. */
	val currentIndexingServiceManager: IndexingServiceManager?
		get() = synchronized(indexingServiceManagerLock) { _indexingServiceManager }

	@Volatile
	internal var pluginProjectCached: Boolean? = null

	override var gradleBuild: GradleModels.GradleBuild? = null
	override var workspace: Workspace? = null

	override var androidBuildVariants: Map<String, BuildVariantInfo> = emptyMap()
		@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
		internal set

	/**
	 * The project directory path, or an empty string when [projectPath] has not yet been
	 * initialized (e.g. the OS recreated EditorActivity after process death without routing
	 * through MainActivity). Guarding the lateinit access avoids crashing the caller.
	 */
	override val projectDirPath: String
		get() = if (this::projectPath.isInitialized) projectPath else ""

	override val projectSyncIssues: List<GradleModels.SyncIssue>
		get() = gradleBuild?.syncIssueList ?: emptyList()

	companion object {
		private val log = LoggerFactory.getLogger(ProjectManagerImpl::class.java)

		@JvmStatic
		@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP_PREFIX)
		fun getInstance(): ProjectManagerImpl = IProjectManager.getInstance() as ProjectManagerImpl
	}

	/** Why opening [projectDir] needs a Gradle sync, or null if its saved model can be reused. */
	suspend fun gradleSyncReason(projectDir: File): ProjectSyncHelper.SyncReason? = ProjectSyncHelper.checkSyncNeeded(projectDir)

	override suspend fun setup(gradleBuild: GradleModels.GradleBuild) {
		if (!this::projectPath.isInitialized) {
			log.warn("Project path not initialized before setup(); skipping plugin project cache check.")
			pluginProjectCached = null
		} else {
			pluginProjectCached =
				withContext(Dispatchers.IO) {
					File(projectDir, Environment.PLUGIN_API_JAR_RELATIVE_PATH).exists()
				}
		}

		this.gradleBuild = gradleBuild
		this.workspace =
			Workspace(
				rootProject = GradleProject(gradleBuild.rootProject),
				subProjects =
					gradleBuild.subProjectList.map { project ->
						when {
							project.hasAndroidProject() -> AndroidModule(project)
							project.hasJavaProject() -> JavaModule(project)
							else -> GradleProject(project)
						}
					},
				syncIssues = gradleBuild.syncIssueList,
			)

		val workspace = this.workspace!!
		Memprof.mark("workspace_built")

		// build variants must be updated before the sources and class paths are indexed
		updateBuildVariants { buildVariants ->
			androidBuildVariants = buildVariants
		}

		log.info(
			"Found {} project sync issues: {}",
			gradleBuild.syncIssueCount,
			gradleBuild.syncIssueList,
		)

		withStopWatch("notify indexing services") {
			indexingServiceManager.onProjectSynced()
		}

		withStopWatch("Setup project") {
			Memprof.phase("Index module classpaths and sources", "indexing_complete") {
				val indexerScope = CoroutineScope(Dispatchers.Default)
				val modulesFlow =
					flow {
						workspace.subProjects.filterIsInstance<ModuleProject>().forEach {
							emit(it)
						}
					}

				val jobs =
					modulesFlow.map { module ->
						indexerScope.async {
							module.indexSourcesAndClasspaths()
							if (module is AndroidModule) {
								module.readResources()
							}
						}
					}

				// wait for the indexing to finish
				jobs.toList().awaitAll()
			}
		}
	}

	override fun getAndroidModules(): List<AndroidModule> {
		val workspace = this.workspace ?: return emptyList()
		return workspace.subProjects.mapNotNull { module ->
			if (!module.hasAndroidProject()) {
				return@mapNotNull null
			}

			return@mapNotNull module as AndroidModule
		}
	}

	override fun getAndroidAppModules(): List<AndroidModule> =
		getAndroidModules().filter {
			it.projectType == AndroidModels.ProjectType.ApplicationProject
		}

	override fun getAndroidLibraryModules(): List<AndroidModule> =
		getAndroidModules().filter {
			it.projectType == AndroidModels.ProjectType.LibraryProject
		}

	override fun findModuleForFile(
		file: File,
		checkExistance: Boolean,
	): ModuleProject? {
		if (!isInitialized()) {
			return null
		}

		return this.workspace!!.findModuleForFile(file, checkExistance)
	}

	override fun containsSourceFile(file: Path): Boolean {
		if (!isInitialized()) {
			return false
		}

		if (!Files.exists(file)) {
			return false
		}

		for (module in this.workspace!!.subProjects) {
			if (module !is ModuleProject) {
				continue
			}

			val source = module.compileJavaSourceClasses.findSource(file)
			if (source != null) {
				return true
			}
		}

		return false
	}

	override fun isAndroidResource(file: File): Boolean {
		val module = findModuleForFile(file) ?: return false
		if (module is AndroidModule) {
			return module.getResourceDirectories().find { file.path.startsWith(it.path) } != null
		}
		return false
	}

	override fun destroy() {
		log.info("Destroying project manager")
		this.workspace = null
		pluginProjectCached = null

		/*
		 * Closed inside the lock, so the getter cannot create the next manager before this close is
		 * recorded as pending, which the next manager waits for. Safe to hold: close() only ends the
		 * session lifetime and launches the actual close in the background.
		 */
		synchronized(indexingServiceManagerLock) {
			_indexingServiceManager?.close()
			_indexingServiceManager = null
		}

		(this.androidBuildVariants as? MutableMap?)?.clear()
	}

	/**
	 * Where a resource file created or deleted in the file tree sends its `generateSources` run.
	 *
	 * The direct call by default. The app swaps in Quick Build's generate-sources deferral so a
	 * file added from the file tree parks like a save does: an undeferred build landing under a
	 * live session is handed back as an external build and costs the session a full recompile.
	 * This module cannot see the deferral (it lives in the app), hence the seam.
	 */
	@Volatile
	var resourceChangeBuild: () -> Unit = { generateSources() }

	/**
	 * Hands the resource/source generation tasks to the tooling server and returns immediately.
	 *
	 * @return whether the tasks were actually dispatched. False means the request did nothing:
	 *   no build service, no tooling server, or a Gradle build already in progress. Callers that
	 *   owe the request a retry (the Quick Build generate-sources deferral, added later in this
	 *   stack) key off this, because the in-progress refusal is silent and transient.
	 */
	@JvmOverloads
	fun generateSources(builder: BuildService? = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)): Boolean {
		if (builder == null) {
			log.warn("Cannot generate sources. BuildService is null.")
			return false
		}

		if (!builder.isToolingServerStarted()) {
			flashError(R.string.msg_tooling_server_unavailable)
			return false
		}

		if (builder.isBuildInProgress) {
			return false
		}

		val tasks =
			getAndroidModules().flatMap { module ->
				val variant = module.getSelectedVariant()
				if (variant == null) {
					log.error(
						"Selected build variant for project '{}' not found",
						module.path,
					)
					return@flatMap emptyList()
				}

				val mainArtifact = variant.mainArtifact
				val variantNameCapitalized =
					variant.name.replaceFirstChar {
						if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
					}

				return@flatMap listOf(
					mainArtifact.resGenTaskName,
					mainArtifact.sourceGenTaskName,
					if (module.viewBindingOptions.isEnabled) "dataBindingGenBaseClasses$variantNameCapitalized" else null,
					"process${variantNameCapitalized}Resources",
				).mapNotNull { it?.let { "${module.path}:$it" } }
			}

		builder.executeTasks(*tasks.toTypedArray()).whenComplete { result, taskErr ->
			if (result == null || !result.isSuccessful || taskErr != null) {
				log.warn(
					"Execution for tasks failed: {} {}",
					tasks,
					taskErr ?: "",
				)
			} else {
				notifyProjectUpdate()
			}
		}
		return true
	}

	fun notifyProjectUpdate() {
		executeAsync {
			workspace?.apply {
				subProjects.forEach { subproject ->
					if (subproject is ModuleProject) {
						subproject.indexSources()
					}
				}
			}

			val event = ProjectInitializedEvent()
			event.put(Workspace::class.java, workspace)
			EventBus.getDefault().post(event)
		}
	}

	private fun updateBuildVariants(onUpdated: (Map<String, BuildVariantInfo>) -> Unit = {}) {
		val workspace =
			checkNotNull(this.workspace) {
				"Cannot update build variants. Root project model is null."
			}

		val buildVariants = mutableMapOf<String, BuildVariantInfo>()
		workspace.subProjects.forEach { subproject ->
			if (subproject is AndroidModule) {
				// variant names are not expected to be modified
				val variantNames =
					ImmutableList
						.builder<String>()
						.addAll(subproject.variantList.map { variant -> variant.name })
						.build()

				val variantName =
					subproject.configuredVariantName
						?: subproject.variantList.firstOrNull()?.name
						?: IAndroidProject.DEFAULT_VARIANT

				buildVariants[subproject.path] =
					BuildVariantInfo(subproject.path, variantNames, variantName)
			}
		}

		onUpdated(buildVariants)
	}

	private fun isInitialized() = workspace != null

	private fun generateSourcesIfNecessary(event: FileEvent) {
		if (!isAndroidResource(event.file)) {
			return
		}

		resourceChangeBuild()
	}

	@Suppress("unused")
	@Subscribe(threadMode = ThreadMode.ASYNC)
	fun onFileSaved(event: DocumentSaveEvent) {
		event.file.apply {
			if (isDirectory()) {
				return@apply
			}

			if (extension != "xml") {
				return@apply
			}

			val module =
				IProjectManager.getInstance().findModuleForFile(this, false) ?: return@apply
			if (module !is AndroidModule) {
				return@apply
			}

			val isResource =
				module.defaultSources(ArtifactScope.Main)?.resDirs?.any {
					this.pathString.contains(it.path)
				} ?: false

			if (isResource) {
				module.updateResourceTable()
			}
		}
	}

	@Suppress("unused")
	@Subscribe(threadMode = ThreadMode.BACKGROUND)
	fun onFileCreated(event: FileCreationEvent) {
		generateSourcesIfNecessary(event)

		if (DocumentUtils.isJavaFile(event.file.toPath())) {
			IProjectManager.getInstance().findModuleForFile(event.file, false)?.let { module ->
				// add the source node entry to main's trie and/or the test scopes' that see this file
				module.javaSourceClassesFor(event.file).forEach { (trie, sourceRoot) ->
					trie.append(event.file.toPath(), sourceRoot)
				}
			}
		}
	}

	@Suppress("unused")
	@Subscribe(threadMode = ThreadMode.BACKGROUND)
	fun onFileDeleted(event: FileDeletionEvent) {
		generateSourcesIfNecessary(event)

		// Remove the source node entry
		// Do not check for Java file DocumentUtils.isJavaFile(...) as it checks for file existence as
		// well. As the file is already deleted, it will always return false
		if (event.file.extension == "java") {
			removeJavaSource(event.file)
		}
	}

	/** Removes [file] from every Java source trie of its module. */
	private fun removeJavaSource(file: File) {
		IProjectManager
			.getInstance()
			.findModuleForFile(file, false)
			?.allJavaSourceClasses()
			?.forEach { trie -> trie.findSource(file.toPath())?.let { it.parent?.removeChild(it) } }
	}

	@Suppress("unused")
	@Subscribe(threadMode = ThreadMode.BACKGROUND)
	fun onFileRenamed(event: FileRenameEvent) {
		generateSourcesIfNecessary(event)

		// Do not check for Java file DocumentUtils.isJavaFile(...) as it checks for file existence as
		// well. As the file is already renamed to another filename, it will always return false
		if (event.file.extension == "java") {
			removeJavaSource(event.file)
		}

		if (DocumentUtils.isJavaFile(event.newFile.toPath())) {
			IProjectManager.getInstance().findModuleForFile(event.newFile, false)?.let { module ->
				module.javaSourceClassesFor(event.newFile).forEach { (trie, sourceRoot) ->
					trie.append(event.newFile.toPath(), sourceRoot)
				}
			}
		}
	}
}

private val unreadableClasspathJarsLog = LoggerFactory.getLogger("UnreadableClasspathJars")

/**
 * Surfaces unreadable classpath JARs [names] to the user - naming the offending dependency and
 * offering a recovery path (re-sync) - instead of silently dropping its code-completion symbols.
 *
 * Called once per indexing pass with the names of every JAR that pass could not open; a no-op for
 * an empty list.
 */
fun reportUnreadableClasspathJars(names: List<String>) {
	if (names.isEmpty()) {
		return
	}

	unreadableClasspathJarsLog.warn("Skipped {} unreadable classpath JAR(s) during indexing: {}", names.size, names)

	val context = BaseApplication.baseInstance
	val shown = names.take(3).joinToString(", ")
	val list =
		if (names.size > 3) {
			context.getString(R.string.msg_unreadable_classpath_jars_overflow, shown, names.size - 3)
		} else {
			shown
		}
	flashError(context.getString(R.string.msg_unreadable_classpath_jars, list))
}
