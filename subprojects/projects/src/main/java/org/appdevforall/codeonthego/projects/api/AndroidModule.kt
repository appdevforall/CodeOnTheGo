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

package org.appdevforall.codeonthego.projects.api

import com.android.SdkConstants
import com.android.aaptcompiler.AaptResourceType
import com.android.aaptcompiler.ResourceTable
import com.google.protobuf.MessageLite
import org.appdevforall.codeonthego.builder.model.UNKNOWN_PACKAGE
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.models.ArtifactScope
import org.appdevforall.codeonthego.projects.models.artifact
import org.appdevforall.codeonthego.projects.models.bootClassPaths
import org.appdevforall.codeonthego.projects.models.buildDir
import org.appdevforall.codeonthego.projects.models.classJars
import org.appdevforall.codeonthego.projects.models.classesJar
import org.appdevforall.codeonthego.projects.models.compileJarFiles
import org.appdevforall.codeonthego.projects.models.javaDirs
import org.appdevforall.codeonthego.projects.models.kotlinDirs
import org.appdevforall.codeonthego.projects.models.resDirs
import org.appdevforall.codeonthego.projects.models.resFolder
import org.appdevforall.codeonthego.tooling.api.util.findPackageName
import org.appdevforall.codeonthego.utils.withStopWatch
import org.appdevforall.codeonthego.xml.resources.ResourceTableRegistry
import org.appdevforall.codeonthego.xml.versions.ApiVersions
import org.appdevforall.codeonthego.xml.versions.ApiVersionsRegistry
import org.appdevforall.codeonthego.xml.widgets.WidgetTable
import org.appdevforall.codeonthego.xml.widgets.WidgetTableRegistry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * A [GradleProject] model implementation for Android modules which is exposed to other modules and
 * provides additional helper methods.
 *
 * @author Akash Yadav
 */
open class AndroidModule(
	delegate: GradleModels.GradleProject,
) : ModuleProject(delegate),
	AndroidModels.AndroidProjectOrBuilder by delegate.androidProject {
	companion object {
		private val log = LoggerFactory.getLogger(AndroidModule::class.java)
	}

	init {
		check(delegate.hasAndroidProject()) {
			"Project is not an Android module: $path"
		}
	}

	override fun isInitialized(): Boolean = super.isInitialized()

	override fun getDefaultInstanceForType(): MessageLite? = super.getDefaultInstanceForType()

	fun getGeneratedJar(): File = classesJar ?: File("does-not-exist.jar")

	override fun getClassPaths(): Set<File> = getModuleClasspaths()

	fun getVariant(name: String): AndroidModels.AndroidVariant? = variantList.firstOrNull { it.name == name }

	/** The default source provider of [scope] (`src/main`, `src/test`, ...), if the module has one. */
	internal fun defaultSources(scope: ArtifactScope): AndroidModels.SourceProvider? = mainSourceSet?.sourceProvidersMap?.get(scope.key)

	/** What the selected variant's [scope] component adds over its default source set. */
	private fun variantSources(scope: ArtifactScope): AndroidModels.VariantArtifactSources? =
		getSelectedVariant()?.artifactSourcesMap?.get(scope.key)

	/** The dependencies of the selected variant's [scope] component, if the variant has it. */
	private fun dependenciesOf(scope: ArtifactScope): AndroidModels.ArtifactDependencies? = variantDependencies.artifactsMap[scope.key]

	fun getResourceDirectories(): Set<File> {
		if (mainSourceSet == null) {
			log.error("No main source set found in application module: {}", name)
			return emptySet()
		}

		val dirs = mutableSetOf<File>()
		dirs.addAll(defaultSources(ArtifactScope.Main)?.resDirs ?: emptyList())

		// src/<buildType>/res, src/<flavor>/res and the variant's own res dir are resources of the
		// selected variant as much as src/main/res is; a save there must regenerate R too.
		variantSources(ArtifactScope.Main)?.variantSourceProvidersList?.forEach { provider ->
			dirs.addAll(provider.resDirs)
		}

		val dependencies = getCompileModuleProjects().filterIsInstance<AndroidModule>()

		for (dependency in dependencies) {
			dirs.addAll(dependency.getResourceDirectories())
		}

		return dirs
	}

	// The components the selected variant has: one AGP does not report for it is no scope, even if
	// the module has its source set (src/androidTest while a non-tested build type is selected).
	override fun getKnownSourceSetDirectories(): Set<File> = sourceSetDirPathsList.mapTo(LinkedHashSet(), ::File)

	override fun getArtifactScopes(): List<ArtifactScope> =
		(listOf(ArtifactScope.Main) + variantDependencies.artifactsMap.keys.mapNotNull(ArtifactScope::fromKey))
			.distinct()
			.sortedWith(ArtifactScope.ORDER)

	override fun getSourceDirectories(scope: ArtifactScope): Set<File> {
		if (mainSourceSet == null) {
			log.warn(
				"No main source set is available for project {}. Cannot get source directories.",
				name,
			)
			return emptySet()
		}
		if (scope != ArtifactScope.Main && dependenciesOf(scope) == null) {
			return emptySet()
		}
		val provider = defaultSources(scope) ?: return emptySet()
		val variant = variantSources(scope)

		// src/<buildType>, src/<flavor>, src/<variant> and their test counterparts are compiled
		// with the default source set whenever this variant is selected.
		val layers = variant?.variantSourceProvidersList.orEmpty().flatMap { it.javaDirs + it.kotlinDirs }

		// build/generated/**: AIDL, BuildConfig, kapt, KSP and every other generated source
		val generated = variant?.generatedSourceFolderPathsList.orEmpty().map(::File)
		return (provider.javaDirs + provider.kotlinDirs + layers + generated).toSet()
	}

	override fun getCompileSourceDirectories(): Set<File> {
		val dirs = mutableSetOf<File>()
		dirs.addAll(getSourceDirectories())
		getCompileModuleProjects().forEach { dirs.addAll(it.getSourceDirectories()) }
		return dirs
	}

	override fun getTestFixturesModuleProjects(scope: ArtifactScope): List<ModuleProject> {
		if (scope == ArtifactScope.Main) {
			return emptyList()
		}
		return directProjectDependencies(scope)
			.filter { (library, _) -> library.projectInfo.isTestFixtures }
			.map { (_, module) -> module }
			.distinctBy { it.path }
	}

	override fun getCompileModuleProjects(scope: ArtifactScope): List<ModuleProject> {
		if (scope == ArtifactScope.Main) {
			return getCompileModuleProjects()
		}
		// Seeded with this module so a test fixture that depends back on it (`:testutils` ->
		// `:app`) is not re-expanded. Not on the recursion path: that back-edge is legal, not a cycle.
		val visited = hashSetOf(path)
		val recursionPath = ArrayDeque<String>()
		val result = mutableListOf<ModuleProject>()
		for ((_, module) in directProjectDependencies(scope)) {
			result.add(module)
			result.addAll(module.getCompileModuleProjects(visited, recursionPath))
		}
		return result.filter { it.path != path }.distinctBy { it.path }
	}

	/** The project libraries at the root of [scope]'s compile graph, with their modules, excluding this one. */
	private fun directProjectDependencies(scope: ArtifactScope): List<Pair<AndroidModels.Library, ModuleProject>> {
		val graph = dependenciesOf(scope)?.compileGraph ?: return emptyList()
		val root = IProjectManager.getInstance().workspace ?: return emptyList()
		return graph.rootList
			.mapNotNull { nodeId -> graph.nodeList.getOrNull(nodeId)?.let { graph.keyList.getOrNull(it.keyId) } }
			.mapNotNull { key -> variantDependencies.librariesMap[key] }
			.filter { it.type == AndroidModels.LibraryType.Project }
			.mapNotNull { library ->
				(root.findByPath(library.projectInfo.projectPath) as? ModuleProject)
					?.takeIf { it.path != path }
					?.let { library to it }
			}
	}

	override fun getCompileClasspaths(
		scope: ArtifactScope,
		excludeSourceGeneratedClassPath: Boolean,
	): Set<File> {
		if (scope == ArtifactScope.Main) {
			return getCompileClasspaths(excludeSourceGeneratedClassPath)
		}
		val artifact = dependenciesOf(scope) ?: return emptySet()
		val project = IProjectManager.getInstance().workspace ?: return emptySet()

		val result = getCompileClasspaths(excludeSourceGeneratedClassPath).toMutableSet()
		val graph = artifact.compileGraph
		collectLibraries(
			root = project,
			graph = graph,
			nodeIds = graph.rootList,
			result = result,
			excludeSourceGeneratedClassPath = excludeSourceGeneratedClassPath,
			visited = HashSet(),
			// A test graph that reaches back to this module must not re-expand it.
			moduleVisited = hashSetOf(path),
		)
		return result
	}

	override fun getModuleClasspaths(): Set<File> =
		mutableSetOf<File>().apply {
			add(getGeneratedJar())
			addAll(getSelectedVariant()?.mainArtifact?.classJars ?: emptyList())
		}

	override fun getCompileClasspaths(
		excludeSourceGeneratedClassPath: Boolean,
		visited: MutableSet<String>,
	): Set<File> {
		val project = IProjectManager.getInstance().workspace ?: return emptySet()

		// Guard against cyclic project-dependency graphs: contribute each module's classpaths at most
		// once so a cycle (:a -> :b -> :a) terminates instead of recursing until the stack overflows.
		if (!visited.add(path)) {
			return emptySet()
		}

		// After the guard: a cyclic re-entry must not clear the flag while the outer walk is running.
		reportedGraphDamage = false

		val result = mutableSetOf<File>()
		if (excludeSourceGeneratedClassPath) {
			// TODO: The mainArtifact.classJars are technically generated from source files
			// 	But they're also kind-of not and are required for resolving R.* symbols
			// 	Should we instead split this API into more fine-tuned getters?
			result.addAll(
				getSelectedVariant()?.mainArtifact?.classJars ?: emptyList(),
			)
		} else {
			result.addAll(getModuleClasspaths())
		}
		val graph = dependenciesOf(ArtifactScope.Main)?.compileGraph ?: AndroidModels.DependencyGraph.getDefaultInstance()
		collectLibraries(
			root = project,
			graph = graph,
			nodeIds = graph.rootList,
			result = result,
			excludeSourceGeneratedClassPath = excludeSourceGeneratedClassPath,
			visited = HashSet(),
			moduleVisited = visited,
		)
		return result
	}

	override fun getIntermediateClasspaths(): Set<File> {
		val result = mutableSetOf<File>()
		val variant = getSelectedVariant()?.name ?: "debug"
		val buildDirectory = delegate.buildDir

		val kotlinClasses = File(buildDirectory, "tmp/kotlin-classes/$variant")
		if (kotlinClasses.exists()) {
			result.add(kotlinClasses)
		}

		listOf("intermediates/javac/$variant", "intermediates/built_in_kotlinc/$variant").forEach { dir ->
			result += findUnder(File(buildDirectory, dir), maxDepth = 2) { it.name == "classes" && it.isDirectory }
		}

		val rClassJarDirs =
			listOf(
				"intermediates/compile_and_runtime_not_namespaced_r_class_jar/$variant",
				"intermediates/compile_and_runtime_r_class_jar/$variant",
			)
		rClassJarDirs.forEach { dir ->
			result += findUnder(File(buildDirectory, dir)) { it.name == "R.jar" && it.isFile }
		}

		return result
	}

	private fun findUnder(
		root: File,
		maxDepth: Int = Int.MAX_VALUE,
		predicate: (File) -> Boolean,
	): Sequence<File> = if (root.exists()) root.walkTopDown().maxDepth(maxDepth).filter(predicate) else emptySequence()

	override fun getRuntimeDexFiles(): Set<File> {
		val result = mutableSetOf<File>()
		val variant = getSelectedVariant()?.name ?: "debug"
		val buildDirectory = delegate.buildDir

		log.info(
			"getRuntimeDexFiles: buildDir={}, variant={}",
			buildDirectory.absolutePath,
			variant,
		)

		val dexDir = File(buildDirectory, "intermediates/dex/$variant")
		log.info("  Checking dexDir: {} (exists: {})", dexDir.absolutePath, dexDir.exists())
		if (dexDir.exists()) {
			dexDir
				.walkTopDown()
				.filter { it.name.endsWith(".dex") && it.isFile }
				.forEach {
					log.info("    Found DEX: {}", it.absolutePath)
					result.add(it)
				}
		}

		val mergeProjectDexDir = File(buildDirectory, "intermediates/project_dex_archive/$variant")
		log.info(
			"  Checking project_dex_archive: {} (exists: {})",
			mergeProjectDexDir.absolutePath,
			mergeProjectDexDir.exists(),
		)
		if (mergeProjectDexDir.exists()) {
			mergeProjectDexDir
				.walkTopDown()
				.filter { it.name.endsWith(".dex") && it.isFile }
				.forEach {
					log.info("    Found DEX: {}", it.absolutePath)
					result.add(it)
				}
		}

		log.info("  Total DEX files found: {}", result.size)
		return result
	}

	/**
	 * Whether the current traversal has already reported a damaged dependency-graph index.
	 *
	 * Deliberately unsynchronised: two concurrent classpath computations can cost an extra log line
	 * or swallow one, neither of which is worth a lock on this path.
	 */
	@Volatile
	private var reportedGraphDamage = false

	/**
	 * Report the first out-of-range graph index seen in the current traversal.
	 *
	 * A truncated node table makes every index dangle, so warning per index would put tens of
	 * thousands of lines in the log on every classpath refresh. One line per traversal says the
	 * same thing.
	 */
	private fun logLostGraphEntry(
		nodeId: Int,
		keyId: Int?,
	) {
		if (reportedGraphDamage) {
			return
		}

		reportedGraphDamage = true
		val entry = if (keyId == null) "node index $nodeId" else "key index $keyId of node $nodeId"
		log.warn(
			"Dependency graph {} in module {} is out of range; the project cache looks damaged." +
				" Re-sync the project if symbols fail to resolve.",
			entry,
			path,
		)
	}

	/**
	 * Recursively collect the compile classpath entries contributed by the [graph] nodes at
	 * [nodeIds] into [result], guarding against cycles.
	 *
	 * @param root The workspace used to resolve project dependencies by path.
	 * @param graph The flat dependency graph the node indices address.
	 * @param nodeIds Indices into [graph] of the nodes to expand at this level.
	 * @param result The accumulating set of classpath files.
	 * @param excludeSourceGeneratedClassPath Whether to exclude source-generated classpath entries.
	 * @param visited Keys of dependency-graph nodes already expanded within this module; each node is
	 * expanded at most once so a cyclic graph terminates.
	 * @param moduleVisited Module paths already expanded across modules; threaded into cross-module
	 * recursion so a cyclic PROJECT graph terminates.
	 */
	private fun collectLibraries(
		root: Workspace,
		graph: AndroidModels.DependencyGraph,
		nodeIds: List<Int>,
		result: MutableSet<File>,
		excludeSourceGeneratedClassPath: Boolean,
		visited: MutableSet<String>,
		moduleVisited: MutableSet<String>,
	) {
		val libraryMap = variantDependencies.librariesMap
		for (nodeId in nodeIds) {
			/*
			 * Indices come off disk. The nested form carried each key inline, so a damaged cache
			 * cost a classpath entry; addressing by index would turn the same damage into an
			 * IndexOutOfBoundsException out of a classpath getter, so skip instead. A silently
			 * short classpath reads as phantom unresolved symbols, so say so in the log.
			 */
			val node = graph.nodeList.getOrNull(nodeId)
			val key = node?.let { graph.keyList.getOrNull(it.keyId) }
			if (key == null) {
				logLostGraphEntry(nodeId, node?.keyId)
				continue
			}

			// Guard against cyclic dependency graphs within this module: expand each graph node once.
			if (!visited.add(key)) {
				continue
			}

			val lib = libraryMap[key] ?: continue
			when {
				lib.type == AndroidModels.LibraryType.Project -> {
					val module = root.findByPath(lib.projectInfo!!.projectPath) ?: continue
					if (module !is ModuleProject) {
						continue
					}

					// Cross-module recursion threads moduleVisited so a cyclic PROJECT graph terminates.
					result.addAll(module.getCompileClasspaths(excludeSourceGeneratedClassPath, moduleVisited))
				}

				lib.type == AndroidModels.LibraryType.ExternalAndroidLibrary && lib.hasAndroidLibraryData() -> {
					result.addAll(lib.androidLibraryData.compileJarFiles)
				}

				lib.type == AndroidModels.LibraryType.ExternalJavaLibrary && lib.hasArtifactPath() -> {
					result.add(lib.artifact)
				}
			}

			collectLibraries(
				root = root,
				graph = graph,
				nodeIds = node.dependencyList,
				result = result,
				excludeSourceGeneratedClassPath = excludeSourceGeneratedClassPath,
				visited = visited,
				moduleVisited = moduleVisited,
			)
		}
	}

	override fun getCompileModuleProjects(
		visited: MutableSet<String>,
		recursionPath: ArrayDeque<String>,
	): List<ModuleProject> {
		val root = IProjectManager.getInstance().workspace ?: return emptyList()

		// True cycle: this module is already an ancestor on the current recursion path
		// (e.g. :a -> :b -> :a). Report it and break the cycle.
		if (recursionPath.contains(path)) {
			reportDependencyCycle(recursionPath, path)
			return emptyList()
		}

		// Already fully expanded elsewhere (a diamond / shared dependency, not a cycle): dedup.
		if (!visited.add(path)) {
			return emptyList()
		}

		// After the guard: a cyclic re-entry must not clear the flag while the outer walk is running.
		reportedGraphDamage = false

		recursionPath.addLast(path)
		try {
			val result = mutableListOf<ModuleProject>()

			val graph = dependenciesOf(ArtifactScope.Main)?.compileGraph ?: AndroidModels.DependencyGraph.getDefaultInstance()
			val libraryMap = variantDependencies.librariesMap
			for (nodeId in graph.rootList) {
				val node = graph.nodeList.getOrNull(nodeId)
				val key = node?.let { graph.keyList.getOrNull(it.keyId) }
				if (key == null) {
					logLostGraphEntry(nodeId, node?.keyId)
					continue
				}

				val lib = libraryMap[key] ?: continue
				if (lib.type != AndroidModels.LibraryType.Project) {
					continue
				}

				val module = root.findByPath(lib.projectInfo!!.projectPath) ?: continue
				if (module !is ModuleProject) {
					continue
				}

				result.add(module)
				result.addAll(module.getCompileModuleProjects(visited, recursionPath))
			}

			return result
		} finally {
			recursionPath.removeLast()
		}
	}

	override fun hasExternalDependency(
		group: String,
		name: String,
	): Boolean =
		variantDependencies.librariesMap.values.any { library ->
			library.libraryInfo?.let { libraryInfo ->
				libraryInfo.group == group && libraryInfo.name == name
			} ?: false
		}

	/**
	 * Reads the resource files are creates the [com.android.aaptcompiler.ResourceTable] instances for
	 * the corresponding resource directories.
	 */
	suspend fun readResources() {
		// Read resources in parallel
		withStopWatch("Read resources for module : $path") {
			val resourceReaderScope =
				CoroutineScope(
					Dispatchers.IO + CoroutineName("ResourceReader($path)"),
				)

			val resourceFlow =
				flow {
					emit(getFrameworkResourceTable())
					emit(getResourceTable())
					emit(getDependencyResourceTables())
					emit(getApiVersions())
					emit(getWidgetTable())
				}

			val jobs =
				resourceFlow.map { result ->
					resourceReaderScope.async {
						result
					}
				}

			jobs.toList().awaitAll()
		}
	}

	/**
	 * Get the [ApiVersions] instance for this module.
	 *
	 * @return The [ApiVersions] for this module.
	 */
	fun getApiVersions(): ApiVersions? {
		val platformDir = getPlatformDir()
		if (platformDir != null) {
			return ApiVersionsRegistry.getInstance().forPlatformDir(platformDir)
		}

		return null
	}

	/**
	 * Get the [WidgetTable] instance for this module.
	 *
	 * @return The [WidgetTable] for this module.
	 */
	fun getWidgetTable(): WidgetTable? {
		val platformDir = getPlatformDir()
		if (platformDir != null) {
			return WidgetTableRegistry.getInstance().forPlatformDir(platformDir)
		}

		return null
	}

	/** Get the resource table for this module i.e. without resource tables for dependent modules. */
	fun getResourceTable(): ResourceTable? {
		val namespace = this.namespace ?: return null

		val resDirs = defaultSources(ArtifactScope.Main)?.resDirs ?: return null
		return ResourceTableRegistry.getInstance().forPackage(namespace, *resDirs.toTypedArray())
	}

	/** Updates the resource table for this module. */
	fun updateResourceTable() {
		if (this.namespace == null) {
			return
		}

		CompletableFuture.runAsync {
			val tableRegistry = ResourceTableRegistry.getInstance()
			val resDirs = defaultSources(ArtifactScope.Main)?.resDirs ?: return@runAsync
			tableRegistry.removeTable(this.namespace)
			tableRegistry.forPackage(this.namespace, *resDirs.toTypedArray())
		}
	}

	/**
	 * Get the [ResourceTable] instance for this module's compile SDK.
	 *
	 * @return The [ApiVersions] for this module.
	 */
	fun getFrameworkResourceTable(): ResourceTable? {
		val platformDir = getPlatformDir()
		if (platformDir != null) {
			return ResourceTableRegistry.getInstance().forPlatformDir(platformDir)
		}

		return null
	}

	/**
	 * Get the resource tables for this module as well as it's dependent modules.
	 *
	 * @return The set of resource tables. Empty when project is not initalized.
	 */
	fun getSourceResourceTables(): Set<ResourceTable> {
		val set = mutableSetOf(getResourceTable() ?: return emptySet())
		getCompileModuleProjects().filterIsInstance<AndroidModule>().forEach {
			it.getResourceTable()?.also { table -> set.add(table) }
		}
		return set
	}

	/** Get the resource tables for external dependencies (not local module project dependencies). */
	fun getDependencyResourceTables(): Set<ResourceTable> {
		return mutableSetOf<ResourceTable>().also {
			var deps: Int
			val androidLibraries =
				variantDependencies.librariesMap.values.mapNotNull { library ->
					val packageName =
						library.androidLibraryData?.findPackageName() ?: UNKNOWN_PACKAGE
					if (library.type != AndroidModels.LibraryType.ExternalAndroidLibrary ||
						!library.hasAndroidLibraryData() ||
						!library.androidLibraryData!!.resFolder.exists() ||
						packageName == UNKNOWN_PACKAGE
					) {
						return@mapNotNull null
					}

					library to packageName
				}

			it.addAll(
				androidLibraries
					.also { libs -> deps = libs.size }
					.mapNotNull { (library, packageName) ->
						ResourceTableRegistry.getInstance().let { registry ->
							registry.isLoggingEnabled = false
							registry
								.forPackage(
									packageName,
									library.androidLibraryData!!.resFolder,
								).also {
									registry.isLoggingEnabled = true
								}
						}
					},
			)

			log.info(
				"Created {} resource tables for {} dependencies of module '{}'",
				it.size,
				deps,
				path,
			)
		}
	}

	/**
	 * Checks all the resource tables from this module and returns if any of the tables contain
	 * resources for the the given package.
	 *
	 * @param pck The package to look for.
	 */
	fun findResourceTableForPackage(
		pck: String,
		hasGroup: AaptResourceType? = null,
	): ResourceTable? {
		return findAllResourceTableForPackage(pck, hasGroup).let {
			if (it.isNotEmpty()) {
				return it.first()
			} else {
				null
			}
		}
	}

	/**
	 * Checks all the resource tables from this module and returns if any of the tables contain
	 * resources for the the given package.
	 *
	 * @param pck The package to look for.
	 */
	fun findAllResourceTableForPackage(
		pck: String,
		hasGroup: AaptResourceType? = null,
	): List<ResourceTable> {
		if (pck == SdkConstants.ANDROID_PKG) {
			return getFrameworkResourceTable()?.let { listOf(it) } ?: emptyList()
		}

		val tables: List<ResourceTable> =
			mutableListOf<ResourceTable>().apply {
				getResourceTable()?.let { add(it) }
				addAll(getSourceResourceTables())
				addAll(getDependencyResourceTables())
			}

		val result = mutableListOf<ResourceTable>()
		for (table in tables) {
			val resPck = table.findPackage(pck) ?: continue
			if (hasGroup == null) {
				result.add(table)
				continue
			}
			if (resPck.findGroup(hasGroup) != null) {
				result.add(table)
				continue
			}
		}

		return emptyList()
	}

	/**
	 * Returns all the resource tables associated with this module (including the framework resource
	 * table).
	 *
	 * @return The associated resource tables.
	 */
	fun getAllResourceTables(): Set<ResourceTable> =
		mutableSetOf<ResourceTable>().apply {
			getResourceTable()?.let { add(it) }
			getFrameworkResourceTable()?.let { add(it) }
			addAll(getSourceResourceTables())
			addAll(getDependencyResourceTables())
		}

	/** Get the resource table for the attrs_manifest.xml file. */
	fun getManifestAttrTable(): ResourceTable? {
		val platform = getPlatformDir() ?: return null
		return ResourceTableRegistry.getInstance().getManifestAttrTable(platform)
	}

	/** @see ResourceTableRegistry.getActivityActions */
	fun getActivityActions(): List<String> {
		return ResourceTableRegistry
			.getInstance()
			.getActivityActions(getPlatformDir() ?: return emptyList())
	}

	/** @see ResourceTableRegistry.getBroadcastActions */
	fun getBroadcastActions(): List<String> {
		return ResourceTableRegistry
			.getInstance()
			.getBroadcastActions(getPlatformDir() ?: return emptyList())
	}

	/** @see ResourceTableRegistry.getServiceActions */
	fun getServiceActions(): List<String> {
		return ResourceTableRegistry
			.getInstance()
			.getServiceActions(getPlatformDir() ?: return emptyList())
	}

	/** @see ResourceTableRegistry.getCategories */
	fun getCategories(): List<String> {
		return ResourceTableRegistry
			.getInstance()
			.getCategories(getPlatformDir() ?: return emptyList())
	}

	/** @see ResourceTableRegistry.getFeatures */
	fun getFeatures(): List<String> {
		return ResourceTableRegistry
			.getInstance()
			.getFeatures(getPlatformDir() ?: return emptyList())
	}

	/**
	 * Returns the build variant that is selected by the user. This may return `null` in
	 * some misconfiguration scenarios.
	 */
	fun getSelectedVariant(): AndroidModels.AndroidVariant? {
		val projectManager = IProjectManager.getInstance()

		val info = projectManager.androidBuildVariants[this.path]
		if (info == null) {
			log.error(
				"Failed to find selected build variant for module: '{}'",
				this.path,
			)
			return null
		}

		val variant = this.getVariant(info.selectedVariant)
		if (variant == null) {
			log.error(
				"Build variant with name '{}' not found.",
				info.selectedVariant,
			)
			return null
		}

		return variant
	}

	private fun getPlatformDir() = bootClassPaths.firstOrNull { it.name == "android.jar" }?.parentFile
}
