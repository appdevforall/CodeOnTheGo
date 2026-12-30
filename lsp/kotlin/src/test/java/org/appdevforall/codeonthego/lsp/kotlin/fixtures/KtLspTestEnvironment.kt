package org.appdevforall.codeonthego.lsp.kotlin.fixtures

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.indexing.InMemoryIndex
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolDescriptor
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolIndex
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataDescriptor
import org.appdevforall.codeonthego.indexing.jvm.KtFileMetadataIndex
import org.appdevforall.codeonthego.indexing.util.BackgroundIndexer
import org.appdevforall.codeonthego.lsp.kotlin.compiler.AbstractCompilationEnvironment
import org.appdevforall.codeonthego.lsp.kotlin.compiler.CompilationKind
import org.appdevforall.codeonthego.lsp.kotlin.compiler.DEFAULT_LANGUAGE_VERSION
import org.appdevforall.codeonthego.lsp.kotlin.compiler.KotlinModuleLayout
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.KtSymbolIndex
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.toMetadata
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.KtModule
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.buildKtLibraryModule
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.compiler.registrar.AnalysisApiServiceProviders
import org.appdevforall.codeonthego.lsp.kotlin.compiler.registrar.LspAnalysisApiServiceRegistrar
import org.appdevforall.codeonthego.lsp.kotlin.compiler.services.AnalysisPermissionOptions
import org.appdevforall.codeonthego.lsp.kotlin.compiler.toKtModules
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.platform.permissions.KotlinAnalysisPermissionOptions
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.AnalysisApiSimpleServiceRegistrar
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.StandaloneProjectFactory
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironmentMode
import org.jetbrains.kotlin.cli.jvm.index.JavaRoot
import org.jetbrains.kotlin.com.intellij.mock.MockProject
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.vfs.local.CoreLocalFileSystem
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.pathString
import kotlin.io.path.writeText
import org.jetbrains.kotlin.analysis.api.analyze as ktAnalyze

/**
 * A self-contained Kotlin Analysis API environment for use in plain JVM unit tests.
 *
 * @param baseDir Directory the per-module source roots are created under.
 * @param moduleSpecs Source modules to create, including any dependencies between them.
 * @param extraLibraryJars Additional JARs to add as library modules.
 * @param languageVersion Kotlin language version; defaults to [DEFAULT_LANGUAGE_VERSION].
 * @param jdkRelease JDK release version; defaults to the host JVM's feature version.
 * @param layout When set, the modules are built from it the way production builds them, in place of
 *   [moduleSpecs], and every Kotlin file under its source roots is indexed, as the background indexer
 *   would. Its source roots must exist already.
 */
@OptIn(K1Deprecation::class, KaImplementationDetail::class)
internal class KtLspTestEnvironment(
	baseDir: Path,
	val moduleSpecs: List<TestSourceModuleSpec> = listOf(TestSourceModuleSpec("src")),
	private val extraLibraryJars: List<Path> = emptyList(),
	languageVersion: LanguageVersion = DEFAULT_LANGUAGE_VERSION,
	jdkRelease: Int = checkNotNull(System.getProperty("java.specification.version")).toInt(),
	// false (the historical default here) makes KtPsiFactory produce non-physical files: virtualFile
	// is null and PsiDocumentManager can't find a Document for them, unlike production
	// (CompilationEnvironment leaves this at the AbstractCompilationEnvironment default of true).
	// Tests that open a document and drive resolution/ranges through it (the live-document path)
	// need true to be representative; everything else keeps the historical false.
	enableParserEventSystem: Boolean = false,
	private val layout: KotlinModuleLayout? = null,
) : AbstractCompilationEnvironment(
		name = "test",
		kind = CompilationKind.Default,
		intellijPluginRoot = findIntellijPluginRoot(),
		jdkHome = Path.of(System.getProperty("java.home")),
		jdkRelease = jdkRelease,
		languageVersion = languageVersion,
		applicationEnvironmentMode = KotlinCoreApplicationEnvironmentMode.UnitTest,
		enableParserEventSystem = enableParserEventSystem,
	) {
	/**
	 * One root per spec, in spec order. Declared before the `init` block below: `initialize()`
	 * builds the modules and would otherwise read these before they are assigned.
	 */
	val sourceRoots: List<Path> =
		moduleSpecs.map { spec -> baseDir.resolve(spec.dirName).createDirectories() }

	/**
	 * Invoked with every query the backing symbol index receives, before it runs.
	 *
	 * The fixture aliases one index as both `sourceIndex` and `libraryIndex`, so a single
	 * `findSymbolBySimpleName` call fires this hook twice. The hook exists so a test can observe
	 * state *at query time* rather than after the fact, which is the only way to assert what a query
	 * does or does not run inside.
	 */
	@Volatile
	var onSymbolIndexQuery: ((IndexQuery) -> Unit)? = null

	/** Parent of every job the symbol index launches, so a test can wait for one. Declared before `init`, as above. */
	val indexJob = SupervisorJob()

	private val rootByModule: Map<String, Path> =
		moduleSpecs.map { it.name }.zip(sourceRoots).toMap()

	private lateinit var localFileSystem: CoreLocalFileSystem

	init {
		try {
			initialize(::buildModules, ::buildKtSymbolIndex)
			layout?.let(::indexSourceRoots)
		} catch (failure: Throwable) {
			/*
			 * A throwing constructor never hands the instance to KtLspTestRule, so its finally has
			 * nothing to close and the refcounted, process-wide application environment leaks for the
			 * rest of the suite - one bad TestSourceModuleSpec would reproduce the suite-wide OOM.
			 * Release it here, where the half-built instance is still reachable.
			 */
			runCatching { closeInWriteAction() }.exceptionOrNull()?.let(failure::addSuppressed)
			throw failure
		}
	}

	// The fixture aliases one in-memory index as both source and library.
	override val unimportedSymbolIndexes: List<JvmSymbolIndex>
		get() = listOf(ktSymbolIndex.sourceIndex, ktSymbolIndex.libraryIndex).distinct()

	override fun createServiceRegistrars(): List<AnalysisApiSimpleServiceRegistrar> =
		listOf(
			LspAnalysisApiServiceRegistrar(
				provider =
					AnalysisApiServiceProviders.Production
						.toBuilder()
						.apply {
							appService(KotlinAnalysisPermissionOptions::class, replace = true) {
								AnalysisPermissionOptions(defaultIsAnalysisAllowedOnEdt = true)
							}
						}.build(),
			),
		)

	override fun postInit(libraryRoots: List<JavaRoot>) {
		super.postInit(libraryRoots)
		localFileSystem = applicationEnv.localFileSystem
	}

	private fun buildModules(
		project: MockProject,
		applicationEnv: KotlinCoreApplicationEnvironment,
	): List<KtModule> {
		layout?.let { return it.toKtModules(project, applicationEnv) }

		val jdkModule =
			buildKtLibraryModule(project, applicationEnv) {
				id = "jdk"
				isSdk = true
				addContentRoot(jdkHome)
			}

		val stdlibModule =
			findKotlinStdlibJar()?.let { jar ->
				buildKtLibraryModule(project, applicationEnv) {
					id = jar.pathString
					addContentRoot(jar)
					addDependency(jdkModule)
				}
			}

		val extraLibModules =
			extraLibraryJars.map { jar ->
				buildKtLibraryModule(project, applicationEnv) {
					id = jar.pathString
					addContentRoot(jar)
					addDependency(jdkModule)
					stdlibModule?.let { addDependency(it) }
				}
			}

		val sourceDeps: List<KtModule> =
			buildList {
				add(jdkModule)
				stdlibModule?.let { add(it) }
				addAll(extraLibModules)
			}

		val sourceModules = buildSourceModules(project, sourceDeps)

		return buildList {
			addAll(sourceModules)
			stdlibModule?.let { add(it) }
			addAll(extraLibModules)
			add(jdkModule)
		}
	}

	/**
	 * Builds one [TestKtSourceModule] per spec, in dependency order - a module's dependencies are
	 * constructor arguments, so they must exist first.
	 */
	private fun buildSourceModules(
		project: MockProject,
		libraryDeps: List<KtModule>,
	): List<TestKtSourceModule> {
		val specByName = moduleSpecs.associateBy { it.name }
		require(specByName.size == moduleSpecs.size) {
			"Duplicate module names in $moduleSpecs"
		}

		val built = LinkedHashMap<String, TestKtSourceModule>()

		fun build(
			name: String,
			path: List<String>,
		) {
			if (built.containsKey(name)) return
			check(name !in path) {
				"Cyclic test module dependency: ${(path + name).joinToString(" -> ")}"
			}
			val spec = specByName[name] ?: error("Unknown test source module '$name'")
			spec.dependsOn.forEach { build(it, path + name) }
			built[name] =
				TestKtSourceModule(
					project = project,
					name = spec.name,
					roots = setOf(checkNotNull(rootByModule[name])),
					dependencies = libraryDeps + spec.dependsOn.map { checkNotNull(built[it]) },
					directFriendDependencies = spec.friends.map { checkNotNull(built[it]) { "Friend '$it' must be in dependsOn" } },
					languageVersion = languageVersion,
				)
		}

		moduleSpecs.forEach { build(it.name, emptyList()) }
		return built.values.toList()
	}

	private fun buildKtSymbolIndex(
		modules: List<KtModule>,
		libraryRoots: List<JavaRoot>,
	): KtSymbolIndex {
		val inMemoryJvmBackingIndex = InMemoryIndex(JvmSymbolDescriptor)
		val inMemoryJvmSymbolIndex =
			object : JvmSymbolIndex(inMemoryJvmBackingIndex, BackgroundIndexer(inMemoryJvmBackingIndex)) {
				// ensure we're not filtering out anything
				override fun visibleSourceIds(): Collection<String>? = null

				override fun query(query: IndexQuery): Sequence<JvmSymbol> {
					onSymbolIndexQuery?.invoke(query)
					return super.query(query)
				}

				override fun distinctValues(
					fieldName: String,
					query: IndexQuery,
				): Sequence<String> {
					onSymbolIndexQuery?.invoke(query)
					return super.distinctValues(fieldName, query)
				}
			}

		val inMemoryFileMetaBackingIndex = InMemoryIndex(KtFileMetadataDescriptor)
		val inMemoryFileMetaIndex = KtFileMetadataIndex(inMemoryFileMetaBackingIndex)

		return KtSymbolIndex(
			kind = kind,
			project = project,
			modules = modules,
			fileIndex = inMemoryFileMetaIndex,
			sourceIndex = inMemoryJvmSymbolIndex,
			libraryIndex = inMemoryJvmSymbolIndex,
			scope = CoroutineScope(Dispatchers.Default + indexJob),
		)
	}

	/**
	 * Writes [content] to [relativePath] under the first module's source root, refreshes the VFS,
	 * and returns the corresponding [KtFile].
	 */
	fun createSourceFile(
		relativePath: String,
		content: String,
	): KtFile = createSourceFile(moduleSpecs.first().name, relativePath, content)

	/** As above, but under the source root of the module named [moduleName]. */
	fun createSourceFile(
		moduleName: String,
		relativePath: String,
		content: String,
	): KtFile =
		createFile(moduleName, relativePath, content) as? KtFile
			?: error("Not a Kotlin file: $relativePath")

	/**
	 * Writes [content] to [relativePath] under the source root of the module named [moduleName],
	 * refreshes the VFS, and returns the corresponding [PsiFile].
	 *
	 * Use this for `.java` sources, which are part of a Kotlin source module's content scope but have
	 * no [KtFile]. Kotlin callers want [createSourceFile], which narrows the result.
	 */
	fun createFile(
		moduleName: String,
		relativePath: String,
		content: String,
	): PsiFile {
		val root = rootByModule[moduleName] ?: error("No test source module named '$moduleName'")
		val file = root.resolve(relativePath)
		file.parent.toFile().mkdirs()
		file.writeText(content)

		val vf =
			localFileSystem.refreshAndFindFileByPath(file.pathString)
				?: error("VFS cannot find newly created file: $file")

		modules.filterIsInstance<TestKtSourceModule>().forEach { it.invalidateSearchScope() }

		return project.read {
			PsiManager.getInstance(project).findFile(vf)
				?: error("PSI file not found for: $file")
		}
	}

	/** The [KtFile] at [path], which must already exist on disk. */
	fun ktFile(path: Path): KtFile {
		val vf = localFileSystem.refreshAndFindFileByPath(path.pathString) ?: error("VFS cannot find $path")
		return project.read { PsiManager.getInstance(project).findFile(vf) as? KtFile } ?: error("Not a Kotlin file: $path")
	}

	private fun indexSourceRoots(layout: KotlinModuleLayout) {
		val files =
			layout.modules
				.flatMap { it.sourceRoots }
				.flatMap { root ->
					root
						.toFile()
						.walkTopDown()
						.filter { it.isFile && it.extension == "kt" }
						.toList()
				}
		runBlocking {
			files.forEach { ktSymbolIndex.fileIndex.upsert(ktFile(it.toPath()).toMetadata(project, isIndexed = false)) }
		}
	}

	/**
	 * Runs [action] inside a [KaSession] for [file], acquiring the project read lock first.
	 */
	inline fun <R> analyze(
		file: KtFile,
		crossinline action: KaSession.() -> R,
	): R = project.read { ktAnalyze(file, action) }
}

/**
 * Disposes this environment. Disposing the project model requires an IntelliJ write action; our own
 * `project.write` lock does not supply one, which is why plain `close()` used to fail here.
 */
internal fun KtLspTestEnvironment.closeInWriteAction() {
	ApplicationManager.getApplication().runWriteAction { close() }
}

/**
 * Locates the kotlin-android embeddable JAR that serves as the IntelliJ plugin
 * root for the Analysis API.
 *
 * The JAR is cached by the `externalAssets` Gradle plugin under the name
 * `kt-android.jar` (derived from `jarDependency("kt-android")`).  We find it
 * on the test classpath by name, which works reliably under both plain-JVM and
 * Robolectric classloaders.  A reflection-based fallback handles any environment
 * where the JAR name differs.
 */
private fun findIntellijPluginRoot(): Path {
	// Primary: scan the classpath for the well-known cached names.
	val classPath = System.getProperty("java.class.path") ?: ""
	classPath
		.split(java.io.File.pathSeparator)
		.map { Path.of(it) }
		.firstOrNull {
			// named 'kt-android.jar' when added by external assets plugins
			it.name == "kt-android.jar" ||

				// for local builds, named 'analysis-api-standalone-embeddable-for-ide-X.X.X-SNAPSHOT.jar'
				it.name.matches("analysis-api-standalone-embeddable-for-ide.*\\.jar".toRegex())
		}?.let { return it }

	// Fallback to reflection. This works on a plain JVM where the classloader exposes
	// the code source, but may not work under Robolectric.
	return try {
		val location =
			StandaloneProjectFactory::class.java.protectionDomain
				?.codeSource
				?.location
				?: error("code source is null")
		val path = Path.of(location.toURI())
		check(path.name.endsWith(".jar")) { "resolved to directory, not a JAR: $path" }
		path
	} catch (e: Exception) {
		error(
			"Cannot locate kt-android.jar on the test classpath. " +
				"Ensure the subprojects.kotlinAnalysisApi dependency is included in testImplementation. " +
				"Also verify that the JAR file name matches expected names. " +
				"(reflection fallback also failed: ${e.message})",
		)
	}
}

internal fun findKotlinStdlibJar(): Path? =
	try {
		val location =
			KotlinVersion::class.java.protectionDomain
				?.codeSource
				?.location ?: return null
		Path.of(location.toURI()).takeIf { it.name.endsWith(".jar") }
	} catch (_: Exception) {
		null
	}
