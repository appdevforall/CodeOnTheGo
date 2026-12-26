package org.appdevforall.cotg.quickbuild.daemon

import org.appdevforall.cotg.quickbuild.daemon.compile.IncrementalCompiler
import org.appdevforall.cotg.quickbuild.daemon.dex.DexTool
import org.appdevforall.cotg.quickbuild.daemon.protocol.DaemonHandlers
import org.appdevforall.cotg.quickbuild.daemon.res.Aapt2Link
import org.appdevforall.cotg.quickbuild.daemon.res.BuildR
import org.appdevforall.cotg.quickbuild.daemon.res.RClassGenerator
import org.appdevforall.cotg.quickbuild.protocol.CompileRequest
import org.appdevforall.cotg.quickbuild.protocol.ConfigureRequest
import org.appdevforall.cotg.quickbuild.protocol.DaemonResponse
import org.appdevforall.cotg.quickbuild.protocol.DexRequest
import org.appdevforall.cotg.quickbuild.protocol.Diagnostic
import org.appdevforall.cotg.quickbuild.protocol.RelinkRequest
import org.appdevforall.cotg.quickbuild.protocol.RequestKeys
import org.appdevforall.cotg.quickbuild.protocol.ResponseKeys
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Implements the build ops, holding the warm state between them: `configure` builds the
 * session (classpath snapshots, tool wrappers) and `compile`/`dex`/`relink` reuse it.
 * Failures become ok:false responses; the backstop for anything that still throws is
 * [RequestRouter].
 *
 * @property log takes one already-formatted line of human-readable progress; defaults to stderr,
 *   never stdout, which is protocol-only.
 */
class DaemonService(
	private val log: (String) -> Unit = { System.err.println(it) },
) : DaemonHandlers {
	/**
	 * The warm state one `configure` builds and every later op reuses.
	 *
	 * @property compiler holds the IC caches and classpath snapshots, so it must outlive a
	 *   single compile.
	 * @property dexTool owns the r8 [java.net.URLClassLoader]; closed alongside the
	 *   compiler when the session is replaced or shut down, see [release].
	 * @property aapt2Link wraps the resolved aapt2 binary and android.jar.
	 * @property outDir the daemon's scratch root; the `dex` and `res` work dirs hang off it.
	 * @param classpath the configure request's classpath, where the build's R is looked up.
	 */
	private class Session(
		val compiler: IncrementalCompiler,
		val dexTool: DexTool,
		val aapt2Link: Aapt2Link,
		val outDir: File,
		private val classpath: List<File>,
	) {
		/** Where a relink writes the app's R classes; first on the compile classpath. */
		val rClassesDir = File(outDir, R_CLASSES_DIR)

		// The first relink against a proxy app build copies its stable ids and R here. A later
		// Gradle build, such as the deferred generateSources, rewrites both in place: without
		// stable ids it renumbers every resource, and its R lists the session's own resources
		// as the build's.
		private val baselineDir = File(outDir, BASELINE_DIR)

		private val buildRByNamespace = HashMap<String, BuildR>()

		/**
		 * [requested] as it was at the first relink against this proxy app build.
		 *
		 * @return null when the session has no stable ids; [requested] itself when it is missing
		 *   and nothing was copied, for the relink to refuse.
		 * @throws IOException when the copy cannot be made.
		 */
		fun stableIds(requested: File?): File? {
			if (requested == null) return null
			val copy = File(baselineDir, STABLE_IDS_NAME)
			if (copy.isFile) return copy
			if (!requested.isFile) return requested
			Files.createDirectories(baselineDir.toPath())
			val staged = File(baselineDir, "$STABLE_IDS_NAME.tmp")
			Files.copy(requested.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING)
			Files.move(staged.toPath(), copy.toPath(), StandardCopyOption.ATOMIC_MOVE)
			return copy
		}

		/**
		 * The build's R for [namespace] as it was at the first relink against this proxy app build.
		 *
		 * @throws IOException when it cannot be read or recorded.
		 */
		fun buildR(namespace: String): BuildR =
			buildRByNamespace.getOrPut(namespace) {
				val copy = File(baselineDir, "build-r-$namespace.txt")
				if (copy.isFile) {
					BuildR.read(copy)
				} else {
					RClassGenerator.readBuildR(classpath, namespace).also { it.writeTo(copy) }
				}
			}
	}

	private var session: Session? = null

	/**
	 * Checks the toolchain, then builds the session that the later ops reuse. Any unsupplied
	 * tool or missing input file fails here rather than mid-build.
	 *
	 * @param request the session inputs; aapt2/d8Jar/androidJar are all required - the daemon
	 *   never guesses a tool path - and `outDir` is created if absent.
	 * @return ok with `durationMillis`, the protocol version and the scratch filesystem type;
	 *   ok:false with one diagnostic per unsupplied tool, or naming every input file missing
	 *   from disk.
	 */
	override fun configure(request: ConfigureRequest): DaemonResponse {
		// A guessed toolchain is worse than none: it would silently compile against some other
		// SDK's android.jar and only surface on device. Every path is the caller's to supply.
		val unsupplied =
			listOf(
				RequestKeys.AAPT2 to request.aapt2,
				RequestKeys.D8_JAR to request.d8Jar,
				RequestKeys.ANDROID_JAR to request.androidJar,
			).filter { (_, path) -> path.isNullOrBlank() }
				.map { (field, _) -> field }
		if (unsupplied.isNotEmpty()) {
			return DaemonResponse.failure(
				request.id,
				unsupplied.map {
					Diagnostic(
						Diagnostic.Severity.ERROR,
						"configure: $it path not supplied - the daemon does not discover tool paths",
					)
				},
			)
		}
		val aapt2Path = requireNotNull(request.aapt2)
		val d8JarPath = requireNotNull(request.d8Jar)
		val androidJarPath = requireNotNull(request.androidJar)

		val missing =
			(request.classpath + request.compilerPlugins + aapt2Path + d8JarPath + androidJarPath)
				.filter { !File(it).exists() }
		if (missing.isNotEmpty()) {
			return DaemonResponse.failure(request.id, "configure: missing files: ${missing.joinToString()}")
		}
		val outDir = File(request.outDir)
		Files.createDirectories(outDir.toPath())
		// Unless this is a respawn against the same proxy app build, that build's ids may contradict
		// the previous session's R, carried ids and baseline copies, and a constant inlined from
		// any of them would name the wrong resource. A respawn keeps all three, finishing any R
		// swap the dead daemon was killed in. Done before the compiler is built, which snapshots
		// this dir once at construction.
		val rClassesDir = File(outDir, R_CLASSES_DIR)
		try {
			if (request.sameBaseline) {
				RClassGenerator.recover(rClassesDir)
			} else {
				deleteOrThrow(rClassesDir)
				deleteOrThrow(File(outDir, BASELINE_DIR))
				Aapt2Link.resetSessionIds(File(outDir, RES_DIR))
			}
		} catch (e: IOException) {
			return DaemonResponse.failure(request.id, "configure: could not prepare the session's generated R and ids: ${e.message}")
		}
		Files.createDirectories(rClassesDir.toPath())

		// Re-configure replaces the session (e.g. classpath changed -> new snapshots). Build the
		// replacement BEFORE releasing the old one's tools: this can throw, and closing first
		// would leave the still-installed old session holding a closed r8 class loader. That
		// damage is LATENT - a closed URLClassLoader still serves classes it already loaded - so
		// it surfaces later as a NoClassDefFoundError from inside d8.
		val startedAt = System.currentTimeMillis()
		val replacement =
			Session(
				// androidJar goes on the compile classpath too: the variant compile
				// classpath from setup.json carries libraries but not the boot jar.
				// The generated R goes first so it shadows the build's R, which lacks every
				// resource added since; it starts empty, or as the dead daemon left it on a
				// respawn, and each relink rewrites it.
				compiler =
					IncrementalCompiler(
						listOf(rClassesDir) + (request.classpath + androidJarPath).map(::File),
						outDir.toPath(),
						compilerPluginJars = request.compilerPlugins.map(::File),
						// Only the compiler's own warnings about the build (an output stem it
						// cannot derive, so a stale class goes unswept). compileLog is left
						// alone: it carries kotlinc's verbose channel, which would bury the
						// daemon log.
						warn = log,
						sessionWrittenClasspath = setOf(rClassesDir),
					),
				dexTool =
					DexTool(
						File(d8JarPath),
						File(androidJarPath),
						request.minApi,
						request.classpath.map(::File),
						warn = log,
					),
				aapt2Link = Aapt2Link(File(aapt2Path), File(androidJarPath)),
				outDir = outDir,
				classpath = request.classpath.map(::File),
			)
		val durationMillis = System.currentTimeMillis() - startedAt
		session?.let(::release)
		session = replacement
		val fsType = scratchFilesystemType(outDir)
		log(
			"configured: project=${request.projectRoot} classpath=${request.classpath.size} entries, " +
				"snapshots in ${durationMillis}ms, scratch fs=$fsType",
		)
		return DaemonResponse.ok(
			request.id,
			mapOf(
				ResponseKeys.DURATION_MILLIS to durationMillis,
				ResponseKeys.PROTOCOL_VERSION to DaemonResponse.PROTOCOL_VERSION,
				ResponseKeys.SCRATCH_FS_TYPE to fsType,
			),
		)
	}

	/**
	 * Releases a superseded session's tools. Both closes run even if the first throws: each
	 * owns state that otherwise lives for the JVM's lifetime - r8's [java.net.URLClassLoader]
	 * and the Build Tools API engine's per-project caches - on a 2-4 GB phone.
	 *
	 * Per SESSION only. Closing the compiler per compile would discard the warm incremental
	 * state the whole feature rests on.
	 *
	 * @param previous the session being replaced or shut down; unusable afterwards, so it must
	 *   already have been detached from [session] or be on its way out.
	 */
	private fun release(previous: Session) {
		runCatching { previous.compiler.close() }
			.onFailure { log("failed to release the previous session's compiler: $it") }
		runCatching { previous.dexTool.close() }
			.onFailure { log("failed to release the previous session's dex tool: $it") }
		// Logged because WHEN a release happens is the whole correctness question here: a
		// release before its replacement exists strands the live session with closed tools.
		log("released the previous session's tools")
	}

	/**
	 * Releases the live session's tools on the way out of the process, after the request loop
	 * has stopped serving (`shutdown` op or stdin EOF). Idempotent, and a no-op when no
	 * `configure` ever ran.
	 */
	fun shutdown() {
		session?.let(::release)
		session = null
	}

	/**
	 * The work directory's filesystem type (`ext4`, `f2fs`, `fuse`, ...), reported once per
	 * session because it dominates every per-file step: rewriting the same class tree costs
	 * 52x more on Android's FUSE-backed emulated storage than on the app's own filesystem
	 * [measured on a56, ADFA-4128], so a timing row without it is hard to read. Any failure
	 * reports `unknown` rather than failing a configure over telemetry.
	 *
	 * @param outDir the scratch root, which must already exist for the file store to resolve.
	 * @return the filesystem type name, or `unknown` if it could not be read.
	 */
	private fun scratchFilesystemType(outDir: File): String =
		runCatching { Files.getFileStore(outDir.toPath()).type() }
			.getOrNull()
			?.takeIf { it.isNotBlank() }
			?: "unknown"

	/**
	 * Compiles the requested sources and reports the changed class outputs plus phase timings.
	 *
	 * @param request must list every module source in `allSources`, not only the edited ones,
	 *   and repeat them all in `changedFiles` on a session's first compile - and again to
	 *   rebaseline after a failed dex or deploy, which makes `classesChanged` report the whole
	 *   tree instead of a diff against outputs the device never received.
	 * @return ok with `classesDir`, the phase timings and the `classesChanged` path list, or
	 *   ok:false carrying the compiler diagnostics; ok:false if no `configure` ran first.
	 */
	override fun compile(request: CompileRequest): DaemonResponse {
		val session = session ?: return notConfigured(request.id)
		val startedAt = System.currentTimeMillis()
		val result =
			session.compiler.compile(
				request.allSources.map(::File),
				request.changedFiles.map(::File),
				request.removedFiles.map(::File),
			)
		val durationMillis = System.currentTimeMillis() - startedAt
		return when (result) {
			is IncrementalCompiler.Result.Success -> {
				// javaAbiChange names the Java types whose ABI changed and so forced a full
				// Kotlin recompile - the explanation for an otherwise surprising ktToCompile.
				// Omitted when empty, the common case.
				val abiChange = session.compiler.lastJavaAbiChange
				log(
					"compile ok: ${request.changedFiles.size} changed of ${request.allSources.size} " +
						"in ${durationMillis}ms (kotlin=${result.kotlinMillis}ms java=${result.javaMillis}ms " +
						"preSnap=${result.stats.preSnapMillis}ms postSnap=${result.stats.postSnapMillis}ms " +
						"abiSnap=${result.stats.javaAbiSnapMillis}ms ktToCompile=${result.stats.kotlinToCompile} " +
						"ordinal=${result.stats.compileOrdinal}" +
						(if (abiChange.isEmpty()) "" else " javaAbiChange=${abiChange.sorted().joinToString(",")}") +
						")",
				)
				DaemonResponse(
					id = request.id,
					ok = true,
					values =
						mapOf(
							ResponseKeys.CLASSES_DIR to result.classesDir.absolutePath,
							ResponseKeys.DURATION_MILLIS to durationMillis,
							ResponseKeys.KOTLIN_MILLIS to result.kotlinMillis,
							ResponseKeys.JAVA_MILLIS to result.javaMillis,
							ResponseKeys.CLASSES_CHANGED to result.changedClassFiles,
						) + result.stats.toValues(),
					diagnostics = result.warnings,
				)
			}

			is IncrementalCompiler.Result.Failed -> {
				log(
					"compile failed: ${result.diagnostics.size} diagnostics in ${durationMillis}ms " +
						"(ktToCompile=${result.stats.kotlinToCompile} ordinal=${result.stats.compileOrdinal})",
				)
				// Built here rather than through DaemonResponse.failure, which hardcodes an empty
				// values map and is shared with every other failing op. The stats ride the failure
				// because this is the build they are most needed from; the response stays ok=false
				// and carries the same diagnostics it always did.
				DaemonResponse(
					id = request.id,
					ok = false,
					values = mapOf(ResponseKeys.DURATION_MILLIS to durationMillis) + result.stats.toValues(),
					diagnostics = result.diagnostics,
				)
			}
		}
	}

	/**
	 * Dexes the requested class dirs into the session's `dex` output dir.
	 *
	 * @param request `classesDirs` are roots scanned recursively; later roots win a path
	 *   collision, so the compile output goes first and generated proxies after.
	 * @return ok with `dexFile` and the strip/d8 timings, or ok:false with the d8 failure text;
	 *   ok:false if no `configure` ran first.
	 */
	override fun dex(request: DexRequest): DaemonResponse {
		val session = session ?: return notConfigured(request.id)
		val startedAt = System.currentTimeMillis()
		val outDir = File(session.outDir, "dex")
		return when (val result = session.dexTool.dex(request.classesDirs.map(::File), outDir)) {
			is DexTool.Result.Success -> {
				val durationMillis = System.currentTimeMillis() - startedAt
				log(
					"dex ok: ${result.dexFile} in ${durationMillis}ms (strip=${result.stripMillis}ms " +
						"d8=${result.d8Millis}ms over ${result.stats.classFiles} classes / ${result.stats.classBytes} bytes)",
				)
				DaemonResponse.ok(
					request.id,
					mapOf(
						ResponseKeys.DEX_FILE to result.dexFile.absolutePath,
						ResponseKeys.DURATION_MILLIS to durationMillis,
						ResponseKeys.STRIP_MILLIS to result.stripMillis,
						ResponseKeys.D8_MILLIS to result.d8Millis,
					) + result.stats.toValues(),
				)
			}

			is DexTool.Result.Failed -> {
				log("dex failed: ${result.message}")
				DaemonResponse.failure(request.id, result.message)
			}
		}
	}

	/**
	 * Rebuilds the resource apk from the project's res dirs and the library resources.
	 *
	 * @param request `stableIds` and `libraryResources` are optional on the wire but omitting
	 *   either risks a wrong-id crash or an unresolvable reference - see [Aapt2Link]'s KDoc.
	 *   A `stableIds` path that is supplied but missing on disk fails the relink rather than
	 *   silently linking unpinned. A `namespace` also regenerates the session's R from the link.
	 *   `stableIds` and the build's R are read from copies the first relink against the proxy
	 *   app build made.
	 * @return ok with `resourcesArsc` (the full relinked apk) and the aapt2 timings, or ok:false
	 *   carrying the aapt2 diagnostics or naming why R could not be generated; ok:false if no
	 *   `configure` ran first.
	 */
	override fun relink(request: RelinkRequest): DaemonResponse {
		val session = session ?: return notConfigured(request.id)
		val startedAt = System.currentTimeMillis()
		val workDir = File(session.outDir, RES_DIR)
		Files.createDirectories(workDir.toPath())
		// Read before aapt2 runs, so the first relink copies the proxy app build's ids and R
		// before the Gradle build this resource save defers can rewrite them.
		val (stableIds, rTarget) =
			try {
				// Blank-normalised like configure's tool paths: a blank is unsupplied, not File("").
				session.stableIds(request.stableIds?.takeUnless { it.isBlank() }?.let(::File)) to
					request.namespace?.takeUnless { it.isBlank() }?.let { it to session.buildR(it) }
			} catch (e: IOException) {
				return DaemonResponse.failure(request.id, "relink: could not read the proxy app build's ids and R: ${e.message}")
			}
		val result =
			session.aapt2Link.relink(
				request.resDirs.map(::File),
				File(request.manifest),
				workDir,
				stableIds = stableIds,
				libraryResources = request.libraryResources.map(::File),
			)
		val durationMillis = System.currentTimeMillis() - startedAt
		return when (result) {
			is Aapt2Link.Result.Success -> {
				rTarget?.let { (namespace, buildR) ->
					try {
						RClassGenerator.generate(result.textSymbols, namespace, buildR, session.rClassesDir)
					} catch (e: IllegalArgumentException) {
						return DaemonResponse.failure(request.id, "relink: could not generate R: ${e.message}")
					} catch (e: IOException) {
						return DaemonResponse.failure(request.id, "relink: could not generate R: ${e.message}")
					}
				}
				log(
					"relink ok: ${result.resourceApk} in ${durationMillis}ms " +
						"(aapt2compile=${result.compileMillis}ms link=${result.linkMillis}ms)",
				)
				// The wire field is named "resourcesArsc" for protocol stability, but the payload
				// is the full relinked apk rather than a bare table - see Aapt2Link's KDoc.
				DaemonResponse.ok(
					request.id,
					mapOf(
						ResponseKeys.RESOURCES_ARSC to result.resourceApk.absolutePath,
						ResponseKeys.DURATION_MILLIS to durationMillis,
						ResponseKeys.AAPT2_COMPILE_MILLIS to result.compileMillis,
						ResponseKeys.AAPT2_LINK_MILLIS to result.linkMillis,
					),
				)
			}

			is Aapt2Link.Result.Failed -> {
				log("relink failed: ${result.diagnostics.size} diagnostics")
				DaemonResponse.failure(request.id, result.diagnostics)
			}
		}
	}

	private fun notConfigured(id: Long): DaemonResponse =
		DaemonResponse.failure(id, "daemon is not configured: send a 'configure' request first")

	private fun deleteOrThrow(file: File) {
		if (!file.deleteRecursively()) throw IOException("could not delete ${file.absolutePath}")
	}

	private companion object {
		const val RES_DIR = "res"
		const val R_CLASSES_DIR = "r-classes"
		const val BASELINE_DIR = "baseline"
		const val STABLE_IDS_NAME = "stableIds.txt"
	}
}
