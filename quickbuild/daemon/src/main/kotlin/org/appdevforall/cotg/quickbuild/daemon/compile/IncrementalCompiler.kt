package org.appdevforall.cotg.quickbuild.daemon.compile

import org.appdevforall.cotg.quickbuild.protocol.CompileStats
import org.appdevforall.cotg.quickbuild.protocol.Diagnostic
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.CompilationService
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinLogger
import org.jetbrains.kotlin.buildtools.api.ProjectId
import org.jetbrains.kotlin.buildtools.api.SourcesChanges
import org.jetbrains.kotlin.buildtools.api.jvm.ClassSnapshotGranularity
import org.jetbrains.kotlin.buildtools.api.jvm.ClasspathSnapshotBasedIncrementalCompilationApproachParameters
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.CRC32

/** One walk of the class-output tree: '/'-separated relative path -> (size, content checksum). */
private typealias OutputSnapshot = Map<String, Pair<Long, Long>>

/**
 * Compiles a module's Kotlin and Java sources incrementally, so a one-line edit recompiles
 * about one file instead of the whole app.
 *
 * Constraints the Kotlin Build Tools API imposes, none of them visible from the calls below
 * (more in quickbuild/README.md):
 * - Changes must be passed as [SourcesChanges.Known]; `ToBeCalculated` silently degrades to a
 *   full compile, as does a shrunk snapshot path other than exactly
 *   `<rootProjectDir>/shrunk-classpath-snapshot.bin` (it is derived from `setRootProjectDir`).
 * - The caller must pass ALL sources as changed on the first compile, to seed the IC caches.
 * - `assureNoClasspathSnapshotsChanges(true)` is only safe once the shrunk snapshot exists;
 *   before that the engine needs the full classpath comparison to seed.
 * - A shrunk snapshot left in [workDir] by a previous session describes THAT session's
 *   classpath bytes, so `init` fingerprints the jars and discards the snapshot plus the IC
 *   caches on a mismatch - otherwise the first compile asserts "classpath unchanged" over a
 *   classpath a standard Gradle build may have rewritten in place, and stale dependents ship
 *   silently (see [discardStaleIncrementalState]).
 *
 * Java sources take two passes: kotlinc reads them for symbol resolution only, then javac
 * compiles them after Kotlin into the same output dir, which is what compiles Kotlin<->Java
 * cycles. javac's pass is not incremental, and [JavaSourceAbi] decides when a `.java` edit
 * forces a Kotlin recompile - see [kotlinFilesToCompile].
 *
 * Kotlin 2.3 deprecates this [CompilationService] entry point in favor of `KotlinToolchains`.
 * This class is the only caller of it, so a migration stays contained here.
 *
 * @param classpathJars the module's whole compile classpath, boot jar included; snapshotted once
 *   in `init`, so changing it means a new instance, never an in-place edit.
 * @property workDir the daemon-owned scratch root, and the BTA `rootProjectDir` that fixes where
 *   the shrunk snapshot lands - it must not be the user's project dir.
 * @param compilerPluginJars kotlinc plugin jars, each passed as one `-Xplugin`; session-fixed
 *   like the classpath.
 * @param compileLog takes each level-tagged compiler log line as it is produced and retains
 *   nothing, since a session-lifetime copy of the engine's verbose debug channel is real memory
 *   on a 2-4 GB phone.
 * @param warn takes this class's own warnings about the build - not the engine's - so they can
 *   reach the daemon log without the verbose channel coming with them.
 * @param sessionWrittenClasspath entries of [classpathJars] the session itself rewrites between
 *   compiles (the generated R). They are left out of the fingerprint: their bytes change without
 *   the build changing, and a restart over what the session left must keep the caches an
 *   uninterrupted session would have kept.
 */
@OptIn(ExperimentalBuildToolsApi::class)
class IncrementalCompiler(
	classpathJars: List<File>,
	private val workDir: Path,
	compilerPluginJars: List<File> = emptyList(),
	private val compileLog: (String) -> Unit = {},
	private val warn: (String) -> Unit = {},
	sessionWrittenClasspath: Set<File> = emptySet(),
) : AutoCloseable {
	/** Outcome of one compile. */
	sealed interface Result {
		/**
		 * Both passes succeeded, with the outputs they touched and what each phase cost.
		 *
		 * @property classesDir single merged output dir for Kotlin and Java classes.
		 * @property warnings javac's warnings only, already in the protocol shape; a successful
		 *   compile can still carry them. kotlinc runs with `-nowarn` (see [compileKotlin]), so
		 *   it contributes none.
		 * @property changedClassFiles the .class files this compile emitted, rewrote or deleted,
		 *   relative to [classesDir], for the deploy policy to read. Diffed against the LAST
		 *   SUCCESSFUL COMPILE's tree - no deploy ack reaches the daemon, so that tree is only a
		 *   proxy for what the device runs. A compile that declares every source changed is a
		 *   rebaseline and reports the whole tree; a client whose dex or deploy failed recovers
		 *   "changed vs installed" accuracy exactly that way (see [compile]).
		 * @property kotlinMillis wall time of the Kotlin pass (0 when there are no Kotlin sources).
		 * @property javaMillis wall time of the javac pass (0 when there are no Java sources).
		 * @property stats the phases [kotlinMillis]/[javaMillis] do not cover - the two
		 *   output-tree walks and the Java-ABI re-parse - plus this build's source and output
		 *   counts.
		 */
		data class Success(
			val classesDir: File,
			val warnings: List<Diagnostic>,
			val changedClassFiles: List<String>,
			val kotlinMillis: Long = 0,
			val javaMillis: Long = 0,
			val stats: CompileStats = CompileStats(),
		) : Result

		/**
		 * A pass failed; nothing in the output dir should be deployed.
		 *
		 * @property diagnostics the errors that stopped the compile plus any warnings collected
		 *   before it, never empty - an unexplained failure becomes one synthetic error.
		 * @property stats the phases that RAN before the failure, and this build's counts. A
		 *   failing build is the one whose numbers are most worth having: `kotlinToCompile` says
		 *   whether the dirty set we handed the engine contained the edit at all, and 0 vs >= 1
		 *   separates two different causes of a stale mixed-language output. Phases that never
		 *   ran stay 0 - `postSnapMillis` and `changedClasses` are both only reachable after a
		 *   success, so a failure legitimately reports none.
		 */
		data class Failed(
			val diagnostics: List<Diagnostic>,
			val stats: CompileStats = CompileStats(),
		) : Result
	}

	private val service = CompilationService.loadImplementation(IncrementalCompiler::class.java.classLoader)
	private val projectId = ProjectId.ProjectUUID(UUID.randomUUID())
	private val icCachesDir = workDir.resolve("ic")
	private val classesDir = workDir.resolve("classes")
	private val shrunkSnapshot = workDir.resolve("shrunk-classpath-snapshot.bin").toFile()
	private val classpathSnapshots: List<File>
	private val classpathString = classpathJars.joinToString(File.pathSeparator) { it.absolutePath }
	private val classpathFiles = classpathJars

	// Compiler plugins are passed as free-form kotlinc args, one -Xplugin per jar, the same
	// way a CLI invocation would. Session-fixed, like the classpath.
	private val pluginArguments = compilerPluginJars.map { "-Xplugin=${it.absolutePath}" }

	/**
	 * Java type names whose ABI moved in the last compile, forcing a full Kotlin recompile
	 * (see [kotlinFilesToCompile]). Empty when the Java side stayed ABI-stable, which is what
	 * explains an otherwise surprising slow compile.
	 */
	var lastJavaAbiChange: Set<String> = emptySet()
		private set

	// Phase timings/counts measured by compileKotlin and kotlinFilesToCompile on the way past;
	// compile() folds them into the returned CompileStats. Safe as fields because the compiler
	// runs one compile at a time by contract.
	private var javaAbiSnapMillis: Long = 0
	private var kotlinToCompileCount: Int = 0

	/** Compiles served since construction; a `configure` builds a fresh compiler. */
	private var compileCount: Long = 0

	/** Last successful compile's `.java` ABI; null when unknown and Kotlin must be recompiled whole. */
	private var javaAbi: Map<File, JavaSourceAbi.FileAbi>? = null

	/** This compile's `.java` ABI, promoted to [javaAbi] only once the compile succeeds. */
	private var pendingJavaAbi: Map<File, JavaSourceAbi.FileAbi>? = null

	/**
	 * The output tree of the last SUCCESSFUL compile; null before the first one. Not the last
	 * DEPLOYED tree: no deploy ack reaches the daemon, so a compile whose dex or deploy fails
	 * still promotes here, and the client must rebaseline (declare every source changed, or
	 * re-configure) before the diff means "changed vs installed" again. Held across FAILED
	 * compiles for the same reason [javaAbi] is: a failed compile leaves output nobody
	 * deployed, so re-snapshotting at the top of the next compile would adopt those undeployed
	 * classes as already-live and drop them from [Result.Success.changedClassFiles].
	 */
	private var lastGoodOutputs: OutputSnapshot? = null

	init {
		Files.createDirectories(icCachesDir)
		Files.createDirectories(classesDir)
		val fingerprint = discardStaleIncrementalState(classpathJars - sessionWrittenClasspath, compilerPluginJars)
		val snapshotDir = workDir.resolve("cp-snap")
		Files.createDirectories(snapshotDir)
		// Snapshot the fixed session classpath once; a classpath change is a session
		// invalidation (new configure), never an in-place mutation.
		classpathSnapshots =
			classpathJars.mapIndexed { index, jar ->
				// Indexed, not named after the jar: every AAR-derived entry is literally
				// `classes.jar`, so a basename-keyed file would have them overwrite each
				// other and the list would describe only the last of them.
				val snapshot = snapshotDir.resolve("$index-${jar.name}.snap").toFile()
				service
					.calculateClasspathSnapshot(jar, ClassSnapshotGranularity.CLASS_MEMBER_LEVEL)
					.saveSnapshot(snapshot)
				snapshot
			}
		// Committed LAST, once the snapshots it describes actually exist. A throw anywhere
		// above leaves the previous fingerprint in place, so the construction retry
		// re-detects the change and wipes again instead of trusting half-built state.
		fingerprintFile().writeText(fingerprint)
	}

	/**
	 * Discards a previous session's shrunk snapshot and IC caches when this session's classpath
	 * BYTES differ from the ones that produced them.
	 *
	 * The shrunk snapshot is keyed by path alone (`<rootProjectDir>/shrunk-classpath-snapshot.bin`),
	 * so it survives a re-configure into the same [workDir] - and [compileKotlin] then runs
	 * `assureNoClasspathSnapshotsChanges(true)` over a classpath a standard Gradle build may have
	 * rewritten in place (same jar paths, new ABI). Any compile trusting that assertion keeps
	 * dependents of the changed library ABI stale, the worst silent failure this feature has.
	 * Fingerprinting path+size+CRC of every entry - a directory entry by its contents, see
	 * [entryFingerprint] - catches the in-place rewrite; a mismatch (or a
	 * missing fingerprint next to surviving state) wipes both, and the next compile re-seeds from
	 * the fresh per-jar snapshots. Matching bytes keep the warm caches, which re-configures with
	 * an unchanged classpath must not lose.
	 *
	 * @param classpathJars the session classpath, fingerprinted before the per-jar snapshots are
	 *   computed over it.
	 * @param compilerPluginJars the session's kotlinc plugins, fingerprinted the same way: a
	 *   plugin (the Compose compiler above all) changes the bytecode emitted for sources the
	 *   engine would otherwise see as unchanged, so IC caches seeded under one plugin set are
	 *   as stale under another as under a rewritten jar.
	 * @return the computed fingerprint - NOT yet written: `init` commits it as its last
	 *   statement, after the per-jar snapshots exist, so a throw mid-construction cannot leave
	 *   a fingerprint describing snapshots that were never built (which would defeat the
	 *   `assureNoClasspathSnapshotsChanges(true)` guard on the retry).
	 */
	private fun discardStaleIncrementalState(
		classpathJars: List<File>,
		compilerPluginJars: List<File>,
	): String {
		val fingerprint =
			classpathJars.joinToString("\n") { entry ->
				"${entry.absolutePath}|${entryFingerprint(entry)}"
			} +
				compilerPluginJars.joinToString("") { plugin ->
					"\nplugin:${plugin.absolutePath}|${entryFingerprint(plugin)}"
				}
		val file = fingerprintFile()
		val previous = if (file.isFile) file.readText() else null
		if (previous != fingerprint) {
			shrunkSnapshot.delete()
			icCachesDir.toFile().deleteRecursively()
			Files.createDirectories(icCachesDir)
		}
		return fingerprint
	}

	/**
	 * The content half of one classpath entry's fingerprint, after its path.
	 *
	 * A directory entry is real and expected: the Gradle plugin writes the variant's compile
	 * classpath verbatim, and for a Kotlin module that includes the module's own
	 * `build/tmp/kotlin-classes/<variant>`, which javac needs on the classpath. Such an entry has
	 * no useful length of its own - `length()` on a directory is a filesystem constant - so every
	 * file under it is folded in instead, sorted so the walk order cannot change the answer. The
	 * directories that appear here hold one module's classes, not a whole dependency tree, so the
	 * walk is cheap next to the per-jar snapshots that follow it.
	 *
	 * @param entry one classpath entry.
	 * @return its size and CRC for a file, its contents' digest for a directory, and a
	 *   content-free marker for an entry that is neither (a path that vanished between the
	 *   existence check and here).
	 */
	private fun entryFingerprint(entry: File): String =
		when {
			entry.isFile -> {
				"${entry.length()}|${contentCrc(entry)}"
			}

			entry.isDirectory -> {
				entry
					.walkTopDown()
					.filter { it.isFile }
					.map { "${it.toRelativeString(entry)}|${it.length()}|${contentCrc(it)}" }
					.sorted()
					.joinToString(",")
			}

			else -> {
				"${entry.length()}|-1"
			}
		}

	/** One home for the fingerprint path; written only by `init`'s last statement. */
	private fun fingerprintFile(): File = workDir.resolve("classpath-fingerprint.txt").toFile()

	/**
	 * CRC32 of a whole file, streamed - classpath jars run tens of MB, so no
	 * [checksumOf]-style whole-file read on a 2-4 GB phone.
	 *
	 * @param file the jar to checksum; must exist.
	 * @return the CRC32 of its bytes.
	 */
	private fun contentCrc(file: File): Long {
		val crc = CRC32()
		file.inputStream().use { input ->
			val buffer = ByteArray(FINGERPRINT_READ_BUFFER_BYTES)
			while (true) {
				val read = input.read(buffer)
				if (read < 0) break
				crc.update(buffer, 0, read)
			}
		}
		return crc.value
	}

	/**
	 * Runs one compile: the incremental Kotlin pass, then javac over any `.java` sources.
	 *
	 * @param allSources every source in the module, not just the edited ones.
	 * @param changedFiles sources edited since the last compile; pass all of [allSources] on
	 *   the first compile of a session. Declaring every source changed is also the REBASELINE
	 *   signal: the output diff then runs against nothing, reporting the whole tree as changed,
	 *   which is how a client recovers after a failed dex or deploy (see [lastGoodOutputs]).
	 * @param removedFiles sources deleted since the last compile, no longer in [allSources];
	 *   their stale `.class` outputs are cleaned before anything is compiled.
	 * @return [Result.Failed] on any compile error, and also when a removed source's stale
	 *   `.class` could not be deleted.
	 */
	fun compile(
		allSources: List<File>,
		changedFiles: List<File>,
		removedFiles: List<File> = emptyList(),
	): Result {
		// javac never deletes outputs for sources it is no longer given, so a removed .java's
		// stale .class must go before the pre-snapshot - otherwise it survives into the dex,
		// or is reported as a changed output. Removed .kt outputs are the engine's job, via
		// SourcesChanges.Known below.
		val undeleted = deleteJavaOutputs(removedFiles)
		if (undeleted.isNotEmpty()) {
			// Proceeding would dex the stale classes of a deleted source, the exact thing the
			// delete exists to prevent.
			return Result.Failed(
				undeleted.map { stale ->
					Diagnostic(
						Diagnostic.Severity.ERROR,
						"failed to delete stale class output of a removed Java source: ${stale.absolutePath}",
					)
				},
			)
		}
		compileCount++
		javaAbiSnapMillis = 0
		kotlinToCompileCount = 0
		// Reset here, not in kotlinFilesToCompile: a module with no Kotlin sources returns before
		// that runs, and the ok line would then report the previous compile's set as this one's.
		lastJavaAbiChange = emptySet()
		// A compile declaring EVERY source changed is a rebaseline: the session's first compile,
		// or a client that stopped trusting what the device runs because a dex or deploy failed
		// (no deploy ack reaches the daemon - see lastGoodOutputs). Diffing it against the last
		// compile's never-deployed tree would answer "nothing changed" for classes the device
		// has never received, so it diffs against nothing and reports the whole tree.
		val rebaseline = allSources.isNotEmpty() && changedFiles.toSet().containsAll(allSources)
		val preSnapStartedAt = System.currentTimeMillis()
		val before = if (rebaseline) emptyMap() else (lastGoodOutputs ?: snapshotClassOutputs())
		val preSnapMillis = System.currentTimeMillis() - preSnapStartedAt
		val logger = CollectingLogger(compileLog)
		val kotlinStartedAt = System.currentTimeMillis()
		val kotlinResult = compileKotlin(allSources, changedFiles, removedFiles, logger)
		val kotlinMillis = System.currentTimeMillis() - kotlinStartedAt
		if (kotlinResult != CompilationResult.COMPILATION_SUCCESS) {
			val diagnostics = logger.errors.map { KotlincDiagnosticsParser.parse(it, Diagnostic.Severity.ERROR) }.capped("Kotlin")
			return Result.Failed(
				diagnostics.ifEmpty {
					listOf(Diagnostic(Diagnostic.Severity.ERROR, "Kotlin compilation failed: $kotlinResult"))
				},
				statsSoFar(preSnapMillis, allSources.size, javaSources = 0),
			)
		}

		val javaSources = allSources.filter { it.extension == "java" }
		// javac rewrites the outputs of the sources it is handed but deletes none whose
		// declaration is gone, so an edit that drops an anonymous or nested class leaves
		// Outer$1.class behind - untouched, therefore invisible to the output diff, and dexed into
		// every later payload. Sweeping the edited sources here, AFTER the pre-snapshot, both
		// removes it and surfaces the deletion as a changed output for the deploy policy. Scoped
		// to changedFiles because only an edited file can lose a declaration; javac regenerates
		// the primary outputs immediately, since it recompiles all of them anyway.
		val staleNested = deleteJavaOutputs(changedFiles)
		if (staleNested.isNotEmpty()) {
			return Result.Failed(
				staleNested.map { stale ->
					Diagnostic(
						Diagnostic.Severity.ERROR,
						"failed to delete stale class output of a recompiled Java source: ${stale.absolutePath}",
					)
				},
				statsSoFar(preSnapMillis, allSources.size, javaSources.size),
			)
		}
		val javaStartedAt = System.currentTimeMillis()
		val javaDiagnostics =
			if (javaSources.isEmpty()) {
				JavaCompileStep.Result(success = true, diagnostics = emptyList())
			} else {
				JavaCompileStep.compile(
					javaSources = javaSources,
					classpath = classpathFiles + classesDir.toFile(),
					outputDir = classesDir.toFile(),
				)
			}
		val javaMillis = if (javaSources.isEmpty()) 0 else System.currentTimeMillis() - javaStartedAt
		// No kotlinc warnings to merge: compileKotlin passes -nowarn, so javac's
		// diagnostics are the only warnings a result carries.
		if (!javaDiagnostics.success) {
			return Result.Failed(
				javaDiagnostics.diagnostics.capped("javac"),
				statsSoFar(preSnapMillis, allSources.size, javaSources.size),
			)
		}
		// Only a fully successful compile may become the ABI baseline: a failed compile leaves
		// output the caller never deployed, so the next compile must still see the Java side
		// as changed relative to the last good state. Hence committing here, not where the
		// snapshot is taken.
		javaAbi = pendingJavaAbi
		val postSnapStartedAt = System.currentTimeMillis()
		val after = snapshotClassOutputs()
		val changedClassFiles = changedClassOutputs(before, after)
		val postSnapMillis = System.currentTimeMillis() - postSnapStartedAt
		// Same rule as the ABI above: this output only becomes the baseline because the caller
		// can now deploy it - whether the deploy then LANDS is invisible here, which is why a
		// client whose deploy failed must rebaseline (see the field).
		lastGoodOutputs = after
		return Result.Success(
			classesDir = classesDir.toFile(),
			// Capped like the failure path: javac's own -Xmaxwarns bounds this near 100, but
			// that is twice the module's limit riding every successful compile's response.
			warnings = javaDiagnostics.diagnostics.capped("javac"),
			changedClassFiles = changedClassFiles,
			kotlinMillis = kotlinMillis,
			javaMillis = javaMillis,
			stats =
				CompileStats(
					preSnapMillis = preSnapMillis,
					postSnapMillis = postSnapMillis,
					javaAbiSnapMillis = javaAbiSnapMillis,
					allSources = allSources.size,
					kotlinToCompile = kotlinToCompileCount,
					javaSources = javaSources.size,
					changedClasses = changedClassFiles.size,
					compileOrdinal = compileCount,
				),
		)
	}

	/**
	 * Snapshots every .class under [classesDir] as relative path -> (size, content checksum).
	 *
	 * Content, not mtime. javac is not incremental here - it rewrites every Java-derived .class on
	 * every build, byte-identical or not - so an mtime diff reported the module's whole Java half
	 * as changed on a Kotlin-only edit, and the deploy policy then restarted the process for a
	 * component nothing had touched. It also missed the reverse: a same-size rewrite inside one
	 * tick of a coarse-granularity filesystem read as unchanged. A checksum answers both.
	 *
	 * @return '/'-separated relative path -> (size, checksum), empty when the output dir does not
	 *   exist yet.
	 */
	private fun snapshotClassOutputs(): OutputSnapshot {
		val root = classesDir
		if (!Files.isDirectory(root)) return emptyMap()
		val snapshot = HashMap<String, Pair<Long, Long>>()
		Files.walk(root).use { paths ->
			paths.forEach { path ->
				if (Files.isRegularFile(path) && path.toString().endsWith(".class")) {
					val rel = root.relativize(path).toString().replace(java.io.File.separatorChar, '/')
					snapshot[rel] = Files.size(path) to checksumOf(path)
				}
			}
		}
		return snapshot
	}

	/**
	 * CRC32 of one class file's content, paired with its size in [OutputSnapshot] so a checksum
	 * collision alone cannot hide a changed class from the deploy policy.
	 *
	 * @param path the .class file to read.
	 * @return the checksum of its bytes.
	 */
	private fun checksumOf(path: Path): Long {
		val crc = CRC32()
		crc.update(Files.readAllBytes(path))
		return crc.value
	}

	/**
	 * Diffs two output-tree walks into the paths the deploy has to account for.
	 *
	 * @param before the last successful compile's state, or empty on a rebaseline.
	 * @param after this compile's state.
	 * @return added, rewritten AND deleted paths - a deletion has to be in here, since dropping a
	 *   nested class of a restart-sensitive component is a change the deploy policy must see and
	 *   filtering [after] alone can never surface it.
	 */
	private fun changedClassOutputs(
		before: OutputSnapshot,
		after: OutputSnapshot,
	): List<String> = (after.filterKeys { before[it] != after[it] }.keys + (before.keys - after.keys)).sorted()

	/**
	 * Deletes the `.class` outputs of the given `.java` sources - the primary class and any nested
	 * `Outer$Inner.class` beside it - which javac never cleans up itself.
	 *
	 * Two callers, for the two ways an output goes stale. A REMOVED source, whose whole output
	 * would otherwise ride into every later dex. And a RECOMPILED source, whose vanished nested and
	 * anonymous classes javac leaves untouched: edit away an anonymous `Runnable` and `Outer$1.class`
	 * stays, untouched and therefore invisible to the output diff, dexed into every later payload
	 * and still resolvable by name.
	 *
	 * The source may be gone, so its package comes from the path (see [javaClassStem]). A top-level
	 * SECONDARY class (`class Helper` beside `public class Widget` in Widget.java) compiles to
	 * `Helper.class`, which no stem-keyed sweep can reach; closing that needs javac's own
	 * emitted-file list.
	 *
	 * TODO(ADFA-5504): hook javac's emitted-file list (TaskListener/JavaFileManager) to sweep
	 *  top-level secondary classes too. Until then a deleted one stays in the payload dex until
	 *  the next rebaseline: dead weight and name-resolvable, but no wrong behavior for code that
	 *  does not look it up by name.
	 *
	 * @param sources the sources to sweep; non-`.java` entries are ignored here, since the IC
	 *   engine owns Kotlin output deletion.
	 * @return the `.class` files that could not be deleted, on which [compile] must fail rather
	 *   than dex a survivor.
	 */
	private fun deleteJavaOutputs(sources: List<File>): List<File> {
		val classesRoot = classesDir.toFile()
		if (!classesRoot.isDirectory) return emptyList()
		val undeleted = mutableListOf<File>()
		val rootPrefix = classesRoot.canonicalPath + File.separator
		sources.filter { it.extension == "java" }.forEach { javaFile ->
			val relStem =
				javaClassStem(javaFile) ?: run {
					// Not a failure (unlike the undeletable-class branch below): a source
					// outside a java/ or kotlin/ root, as with extraSourceRoots, has no
					// derivable stem. Logged anyway, because a silently unswept output is the
					// stale-class bug this sweep exists to prevent.
					warn(
						"w: cannot derive a class output stem for ${javaFile.path}; its stale outputs are not swept",
					)
					return@forEach
				}
			// relStem is a raw join of path segments, so a `..` in the removed source's path
			// would aim this delete sweep outside the output tree. The paths come from CoGo's
			// own watcher, but nothing here has to trust that.
			val target = File(classesRoot, relStem).canonicalFile
			if (!target.path.startsWith(rootPrefix)) return@forEach
			val pkgDir = target.parentFile ?: return@forEach
			val stem = target.name
			pkgDir.listFiles()?.forEach { candidate ->
				val name = candidate.name
				if (name == "$stem.class" || (name.startsWith("$stem\$") && name.endsWith(".class"))) {
					if (!candidate.delete() && candidate.exists()) {
						undeleted += candidate
					}
				}
			}
		}
		return undeleted
	}

	/**
	 * The output-relative class stem (`com/foo/Bar`) for a `.java` source path, or null when no
	 * source root is found. Path-only, since the file is gone. Prefers a `main/java` or
	 * `main/kotlin` root so a package segment named `java`/`kotlin` deeper in the path isn't
	 * mistaken for the root; otherwise falls back to the last such segment.
	 *
	 * @param javaFile the removed source's path; it need not still exist on disk.
	 * @return the '/'-separated stem without the `.java` suffix, or null when the path has no
	 *   `java`/`kotlin` source root or nothing follows it.
	 */
	private fun javaClassStem(javaFile: File): String? {
		val parts = javaFile.invariantSeparatorsPath.split('/')
		val isMarker = { i: Int -> parts[i] == "java" || parts[i] == "kotlin" }
		val rootIdx =
			parts.indices.lastOrNull { i -> isMarker(i) && i > 0 && parts[i - 1] == "main" }
				?: parts.indices.lastOrNull(isMarker)
				?: return null
		if (rootIdx >= parts.lastIndex) return null
		return parts.subList(rootIdx + 1, parts.size).joinToString("/").removeSuffix(".java")
	}

	/**
	 * First [MAX_DIAGNOSTICS] entries, errors ahead of warnings, plus one marker naming how
	 * many were elided.
	 *
	 * Errors go first so the cap trims warnings: javac reports in source order, and a failed
	 * compile whose first 50 messages were warnings would otherwise show "failed" with the
	 * reason elided. Each severity keeps its own order.
	 *
	 * The marker takes the list's worst severity: a successful compile's warnings must stay
	 * warnings all the way to the panel, which prints an ERROR marker as "error:" under a
	 * "reloaded" line, and the core's Success contract promises no ERROR rides it.
	 *
	 * @param tool names the producer in the marker, so a capped javac list does not read as
	 *   kotlinc's.
	 */
	private fun List<Diagnostic>.capped(tool: String): List<Diagnostic> {
		if (size <= MAX_DIAGNOSTICS) return this
		val (errors, warnings) = partition { it.severity == Diagnostic.Severity.ERROR }
		val severity = if (errors.isEmpty()) Diagnostic.Severity.WARNING else Diagnostic.Severity.ERROR
		return (errors + warnings).take(MAX_DIAGNOSTICS) +
			Diagnostic(severity, "+${size - MAX_DIAGNOSTICS} more $tool diagnostics elided")
	}

	/**
	 * Runs the incremental Kotlin pass; a module with no Kotlin sources succeeds immediately.
	 *
	 * @param allSources every module source; the `.java` ones go to kotlinc for resolution only.
	 * @param changedFiles this edit's changes, narrowed by [kotlinFilesToCompile] before the
	 *   engine sees them.
	 * @param removedFiles this edit's removals; only the non-`.java` ones are passed on.
	 * @param logger collects the compiler's messages, which are the only source of diagnostics.
	 * @return the raw BTA result; anything but `COMPILATION_SUCCESS` fails the compile.
	 */
	private fun compileKotlin(
		allSources: List<File>,
		changedFiles: List<File>,
		removedFiles: List<File>,
		logger: CollectingLogger,
	): CompilationResult {
		val kotlinSources = allSources.filter { it.extension != "java" }
		val javaSources = allSources.filter { it.extension == "java" }
		if (kotlinSources.isEmpty()) {
			// Nothing for a Java ABI change to invalidate; keep no baseline for it either.
			pendingJavaAbi = null
			return CompilationResult.COMPILATION_SUCCESS
		}

		// kotlinc needs the .java sources in compileJvm's source list to resolve a Kotlin file
		// that calls a same-module Java class; the `-Xjava-source-roots` flag is silently ignored
		// by this entry point, and no bytecode is emitted for them (JavaCompileStep does that).
		// The engine tracks no ABI over those sources, so being told a .java file changed tells it
		// nothing - kotlinFilesToCompile has to decide instead.
		val kotlinChanged = kotlinFilesToCompile(kotlinSources, javaSources, changedFiles)

		val strategy = service.makeCompilerExecutionStrategyConfiguration().useInProcessStrategy()
		val config = service.makeJvmCompilationConfiguration().useLogger(logger)
		val icConfig = config.makeClasspathSnapshotBasedIncrementalCompilationConfiguration()
		icConfig.setRootProjectDir(workDir.toFile())
		icConfig.setBuildDir(classesDir.toFile())
		if (shrunkSnapshot.exists()) {
			icConfig.assureNoClasspathSnapshotsChanges(true)
		}
		val parameters =
			ClasspathSnapshotBasedIncrementalCompilationApproachParameters(classpathSnapshots, shrunkSnapshot)
		// Removed Kotlin sources go in SourcesChanges.Known's removed slot: the engine deletes
		// their outputs and recompiles dependents, so a dangling reference surfaces as an
		// ordinary compile error. The engine tracks only Kotlin outputs, so `.java` removals
		// are handled separately in deleteJavaOutputs.
		val kotlinRemoved = removedFiles.filter { it.extension != "java" }
		val changes = SourcesChanges.Known(kotlinChanged, kotlinRemoved)
		config.useIncrementalCompilation(icCachesDir.toFile(), changes, parameters, icConfig)

		val arguments =
			listOf(
				"-classpath",
				classpathString,
				"-d",
				classesDir.toString(),
				"-jvm-target",
				JVM_TARGET,
				"-module-name",
				"quickbuild-payload",
				"-no-stdlib",
				"-no-reflect",
				// Suppresses all kotlinc warnings: on every hot save their noise would drown
				// the errors the user acts on. [Result.Success.warnings] therefore carries
				// only javac's.
				"-nowarn",
			) + pluginArguments
		return service.compileJvm(projectId, strategy, config, kotlinSources + javaSources, arguments)
	}

	/**
	 * The stats for a build that did not finish: the phases that ran, and the counts already
	 * decided. Reads fields, computes nothing - a failure path must not do measurable work.
	 *
	 * @param preSnapMillis the pre-compile output walk, which always ran by either failure point.
	 * @param allSources size of the source set this compile was handed.
	 * @param javaSources `.java` count, or 0 from the Kotlin failure point, where javac never ran
	 *   and the number is not yet known - 0 there means "did not get that far", not "none".
	 * @return stats whose unreached phases (`postSnapMillis`, `changedClasses`) are 0.
	 */
	private fun statsSoFar(
		preSnapMillis: Long,
		allSources: Int,
		javaSources: Int,
	): CompileStats =
		CompileStats(
			preSnapMillis = preSnapMillis,
			javaAbiSnapMillis = javaAbiSnapMillis,
			allSources = allSources,
			kotlinToCompile = kotlinToCompileCount,
			javaSources = javaSources,
			compileOrdinal = compileCount,
		)

	/**
	 * Decides which Kotlin sources this compile must treat as changed, given the engine
	 * tracks no dependencies over the `.java` sources it resolves against.
	 *
	 * A stable Java ABI means exactly the caller's Kotlin changes suffice; any ABI move, or an
	 * ABI that is unknown (first compile, no javac, an unparseable source), recompiles every
	 * Kotlin source - bluntly, since BTA cannot be told of a non-classpath ABI change.
	 *
	 * @param kotlinSources every Kotlin source in the module - the fallback answer.
	 * @param javaSources every `.java` source, fingerprinted here and compared against the last
	 *   successful compile's baseline.
	 * @param changedFiles the caller's changes; the `.java` entries are dropped, since the
	 *   fingerprint, not the caller, decides what a Java edit costs.
	 * @return the Kotlin sources to hand the engine as changed; also updates [lastJavaAbiChange]
	 *   and stages the new baseline, which only a successful compile promotes.
	 */
	private fun kotlinFilesToCompile(
		kotlinSources: List<File>,
		javaSources: List<File>,
		changedFiles: List<File>,
	): List<File> {
		val kotlinChanged = changedFiles.filter { it.extension != "java" }
		val previous = javaAbi
		val snapshotStartedAt = System.currentTimeMillis()
		val current = JavaSourceAbi.snapshot(javaSources, warn)
		javaAbiSnapMillis = System.currentTimeMillis() - snapshotStartedAt
		pendingJavaAbi = current
		val toCompile =
			when {
				previous == null || current == null -> {
					kotlinSources
				}

				else -> {
					val changedTypes = JavaSourceAbi.changedTypeNames(previous, current)
					lastJavaAbiChange = changedTypes
					if (changedTypes.isEmpty()) kotlinChanged else kotlinSources
				}
			}
		kotlinToCompileCount = toCompile.size
		return toCompile
	}

	/**
	 * Releases the compilation service's state for this compiler's project. On the in-process
	 * strategy that state lives for the JVM's lifetime, so a session that re-configures without
	 * this accumulates one project's engine state per configure, on a 2-4 GB phone.
	 *
	 * Per SESSION, never per compile: the retained state IS the warm incremental cache the whole
	 * feature rests on. The instance cannot compile afterwards.
	 */
	override fun close() {
		service.finishProjectCompilation(projectId)
	}

	/**
	 * Collects compiler output per channel; the error channel feeds structured diagnostics.
	 * `internal` rather than private so severity routing is unit-testable - the daemon passes
	 * `-nowarn`, so no real compile can drive the warn channel from a test.
	 *
	 * Errors are kept because the compile's result is built from them, and they die with the
	 * compile. Warnings are collected the same way but cannot reach the result: the daemon
	 * passes `-nowarn`. Every line is only forwarded, never accumulated.
	 *
	 * @property emit takes each line already tagged with its level.
	 */
	internal class CollectingLogger(
		private val emit: (String) -> Unit,
	) : KotlinLogger {
		val errors = mutableListOf<String>()
		val warnings = mutableListOf<String>()

		override val isDebugEnabled: Boolean = true

		override fun error(
			msg: String,
			throwable: Throwable?,
		) {
			errors += msg
			emit("e: $msg")
		}

		override fun warn(
			msg: String,
			throwable: Throwable?,
		) {
			warnings += msg
			emit("w: $msg")
		}

		override fun info(msg: String) {
			emit("i: $msg")
		}

		override fun debug(msg: String) {
			emit("d: $msg")
		}

		override fun lifecycle(msg: String) {
			emit("l: $msg")
		}
	}

	companion object {
		// ART (via d8 desugaring) handles Java-17 bytecode; matches the bundled JDK.
		// Shared with JavaCompileStep's --release so both compilers pin the same level.
		internal const val JVM_TARGET = "17"

		/**
		 * Bound on the diagnostics one failed compile reports; same reason as Aapt2Link's
		 * MAX_DIAGNOSTICS. Deleting a dependency makes kotlinc emit one unresolved-reference
		 * error per use site - hundreds to thousands in a real app - and the whole list rides a
		 * protocol line into a phone-screen panel. `internal` so the boundary is testable.
		 */
		internal const val MAX_DIAGNOSTICS = 50

		/** Read-chunk size for [contentCrc]'s streamed jar checksum. */
		private const val FINGERPRINT_READ_BUFFER_BYTES = 64 * 1024
	}
}
