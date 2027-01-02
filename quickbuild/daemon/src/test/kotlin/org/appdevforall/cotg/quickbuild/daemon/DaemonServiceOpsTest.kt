package org.appdevforall.cotg.quickbuild.daemon

import com.google.common.truth.Truth.assertThat
import org.appdevforall.cotg.quickbuild.daemon.res.BuildR
import org.appdevforall.cotg.quickbuild.daemon.res.RClassGenerator
import org.appdevforall.cotg.quickbuild.protocol.CompileRequest
import org.appdevforall.cotg.quickbuild.protocol.ConfigureRequest
import org.appdevforall.cotg.quickbuild.protocol.DexRequest
import org.appdevforall.cotg.quickbuild.protocol.DexStats
import org.appdevforall.cotg.quickbuild.protocol.Diagnostic
import org.appdevforall.cotg.quickbuild.protocol.RelinkRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The configured-session op paths of [DaemonService]: how each op's tool result becomes a
 * protocol response - failures as ok:false with diagnostics, successes carrying the
 * artifact paths and timings the client deploys and logs from. Complements
 * DaemonServiceTest, which covers configure validation and the compile happy path.
 */
class DaemonServiceOpsTest {
	@TempDir
	lateinit var tempDir: File

	private val service = DaemonService(log = {})

	/**
	 * configure() builds a session whose compiler and dexTool are Closeable, and only
	 * shutdown() releases them. JUnit 5 builds a fresh instance per test method, so without
	 * this the suite accumulates one kotlinc session and one D8 per test until the JVM exits -
	 * which surfaces on a memory-tight machine as an OOM in whichever unrelated test happens
	 * to be running when the budget runs out.
	 */
	@AfterEach
	fun releaseSessionTools() {
		service.shutdown()
	}

	private fun configure(
		aapt2: File = TestSdk.kotlinStdlib(),
		d8Jar: File = TestSdk.kotlinStdlib(),
		androidJar: File = TestSdk.kotlinStdlib(),
		compilerPlugins: List<String> = emptyList(),
		classpath: List<File> = listOf(TestSdk.kotlinStdlib()),
		minApi: Int = ConfigureRequest.DEFAULT_MIN_API,
		service: DaemonService = this.service,
		sameBaseline: Boolean = false,
	) {
		val response =
			service.configure(
				ConfigureRequest(
					id = 1,
					projectRoot = tempDir.absolutePath,
					classpath = classpath.map { it.absolutePath },
					outDir = File(tempDir, "out").absolutePath,
					aapt2 = aapt2.absolutePath,
					d8Jar = d8Jar.absolutePath,
					androidJar = androidJar.absolutePath,
					compilerPlugins = compilerPlugins,
					minApi = minApi,
					sameBaseline = sameBaseline,
				),
			)
		check(response.ok) { "fixture configure failed: ${response.diagnostics}" }
	}

	/**
	 * Relinks a strings.xml declaring [names] with R generated in `demo.app`.
	 *
	 * @param stableIds the proxy app build's stable ids, as the relink request names them.
	 * @return the id the relink gave `fresh`, read from the symbol table R is generated from.
	 */
	private fun relinkStrings(
		vararg names: String,
		stableIds: File? = null,
	): String {
		val resDir = File(tempDir, "res")
		File(resDir, "values").mkdirs()
		File(resDir, "values/strings.xml").writeText(
			names.joinToString("", "<resources>\n", "</resources>\n") { "\t<string name=\"$it\">$it</string>\n" },
		)
		val manifest = File(tempDir, "AndroidManifest.xml").apply { writeText("<manifest package=\"demo.app\" />\n") }
		val relink =
			service.relink(
				RelinkRequest(
					2,
					listOf(resDir.absolutePath),
					manifest.absolutePath,
					stableIds = stableIds?.absolutePath,
					namespace = "demo.app",
				),
			)
		check(relink.ok) { "fixture relink failed: ${relink.diagnostics}" }
		return File(tempDir, "out/res/R.txt").readLines().single { it.startsWith("int string fresh ") }.substringAfterLast(' ')
	}

	/** Asserts that a fresh configure fails, naming [undeletable], while [stuckDir] is read-only. */
	private fun assertConfigureFailsWhileStuck(
		stuckDir: File,
		undeletable: File,
	) {
		assertThat(stuckDir.setWritable(false)).isTrue()
		try {
			val response =
				service.configure(
					ConfigureRequest(
						id = 5,
						projectRoot = tempDir.absolutePath,
						classpath = emptyList(),
						outDir = File(tempDir, "out").absolutePath,
						aapt2 = TestSdk.kotlinStdlib().absolutePath,
						d8Jar = TestSdk.kotlinStdlib().absolutePath,
						androidJar = TestSdk.kotlinStdlib().absolutePath,
					),
				)

			assertThat(response.ok).isFalse()
			assertThat(response.diagnostics.single().message).contains("could not delete ${undeletable.absolutePath}")
		} finally {
			stuckDir.setWritable(true)
		}
	}

	private fun readsFresh(): File =
		File(tempDir, "src/Use.kt").apply {
			parentFile.mkdirs()
			writeText("package demo.app\n\nconst val FRESH = R.string.fresh\n")
		}

	@Test
	fun `a compile failure responds ok-false with the compiler's diagnostics`() {
		configure()
		val broken = File(tempDir, "Broken.kt").apply { writeText("package demo\n\nfun broken(: Int\n") }

		val response = service.compile(CompileRequest(2, listOf(broken.absolutePath), listOf(broken.absolutePath)))

		assertThat(response.ok).isFalse()
		assertThat(response.diagnostics).isNotEmpty()
		assertThat(response.diagnostics.all { it.severity == Diagnostic.Severity.ERROR }).isTrue()
	}

	@Test
	fun `a dex failure responds ok-false with the tool's message`() {
		configure()
		val emptyDir = File(tempDir, "no-classes").apply { mkdirs() }

		val response = service.dex(DexRequest(3, listOf(emptyDir.absolutePath)))

		assertThat(response.ok).isFalse()
		assertThat(response.diagnostics.single().message).contains("no .class files")
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `compile then dex produces a classes dex under the session's out dir`() {
		configure(d8Jar = TestSdk.d8Jar()!!, androidJar = TestSdk.androidJar()!!)
		val source = File(tempDir, "Hello.kt").apply { writeText("package demo\n\nfun hello() = \"hi\"\n") }
		val compile = service.compile(CompileRequest(2, listOf(source.absolutePath), listOf(source.absolutePath)))
		check(compile.ok) { "fixture compile failed: ${compile.diagnostics}" }

		val response = service.dex(DexRequest(3, listOf(compile.values["classesDir"] as String)))

		assertThat(response.ok).isTrue()
		val dexFile = File(response.values["dexFile"] as String)
		assertThat(dexFile.isFile).isTrue()
		assertThat(dexFile.name).isEqualTo("classes.dex")
		assertThat(dexFile.absolutePath).startsWith(File(tempDir, "out").absolutePath)
		// The timing/stat fields a slow row is read by.
		assertThat((response.values["durationMillis"] as Long)).isAtLeast(0)
		assertThat((response.values["stripMillis"] as Long)).isAtLeast(0)
		assertThat((response.values["d8Millis"] as Long)).isAtLeast(0)
		val stats = DexStats.fromValues { key -> (response.values[key] as? Number)?.toLong() }!!
		assertThat(stats.classFiles).isEqualTo(1)
		assertThat(stats.classBytes).isGreaterThan(0)
	}

	/**
	 * ADFA-5425. Below API 24 a payload class implementing a library interface's default method
	 * needs a forwarding method to the desugared companion, which d8 writes only when the daemon
	 * hands it the configured classpath.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `a dex below API 24 forwards a library default method through the configured classpath`() {
		val libJar = greeterLibJar(tempDir)
		configure(
			d8Jar = TestSdk.d8Jar()!!,
			androidJar = TestSdk.androidJar()!!,
			classpath = listOf(TestSdk.kotlinStdlib(), libJar),
			minApi = 21,
		)
		val source = File(tempDir, "Hello.kt").apply { writeText("package demo\n\nclass Hello : lib.Greeter\n") }
		val compile = service.compile(CompileRequest(2, listOf(source.absolutePath), listOf(source.absolutePath)))
		check(compile.ok) { "fixture compile failed: ${compile.diagnostics}" }

		val response = service.dex(DexRequest(3, listOf(compile.values["classesDir"] as String)))

		check(response.ok) { "dex failed: ${response.diagnostics}" }
		val dexFile = File(response.values["dexFile"] as String)
		assertThat(String(dexFile.readBytes(), Charsets.ISO_8859_1)).contains("Llib/Greeter\$-CC;")
	}

	@Test
	fun `a relink failure responds ok-false with error diagnostics`() {
		// The stdlib jar stands in for aapt2: it exists (passes configure) but cannot be
		// executed, so the relink's aapt2 compile step fails and must surface as a
		// response, never a throw.
		configure()
		val resDir = File(tempDir, "res/values").apply { mkdirs() }.parentFile
		File(resDir, "values/strings.xml").writeText("<resources />")
		val manifest = File(tempDir, "AndroidManifest.xml").apply { writeText("<manifest />") }
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("demo:string/app_name = 0x7f010000") }

		// stableIds and libraryResources ride through to the tool even on a failing run.
		val response =
			service.relink(
				RelinkRequest(
					4,
					listOf(resDir.absolutePath),
					manifest.absolutePath,
					stableIds = stableIds.absolutePath,
					libraryResources = listOf(File(tempDir, "lib.flat").absolutePath),
				),
			)

		assertThat(response.ok).isFalse()
		assertThat(response.diagnostics).isNotEmpty()
		assertThat(response.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }).isTrue()
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a relink success carries the linked resource apk and the aapt2 phase timings`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val resDir = File(tempDir, "res/values").apply { mkdirs() }.parentFile
		File(resDir, "values/strings.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Quick Build Demo</string>
			</resources>
			""".trimIndent(),
		)
		val manifest =
			File(tempDir, "AndroidManifest.xml").apply {
				writeText(
					"""
					<?xml version="1.0" encoding="utf-8"?>
					<manifest xmlns:android="http://schemas.android.com/apk/res/android"
						package="demo.quickbuild">
						<application android:label="@string/app_name" />
					</manifest>
					""".trimIndent(),
				)
			}

		val response = service.relink(RelinkRequest(5, listOf(resDir.absolutePath), manifest.absolutePath))

		assertThat(response.ok).isTrue()
		// Wire name kept as "resourcesArsc" for protocol stability; payload is the full apk.
		val resourceApk = File(response.values["resourcesArsc"] as String)
		assertThat(resourceApk.isFile).isTrue()
		assertThat(resourceApk.length()).isGreaterThan(0)
		assertThat(resourceApk.absolutePath).startsWith(File(tempDir, "out").absolutePath)
		assertThat((response.values["durationMillis"] as Long)).isAtLeast(0)
		assertThat((response.values["aapt2CompileMillis"] as Long)).isAtLeast(0)
		assertThat((response.values["aapt2LinkMillis"] as Long)).isAtLeast(0)
	}

	/**
	 * ADFA-5426: one save adds a string and the code reading it, so the relink must leave R
	 * where the following compile resolves it. The relink comes first because the executor
	 * relinks before it compiles whenever a save touches both.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a relink that names the namespace lets the next compile read a string added in the same save`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val resDir = File(tempDir, "res/values").apply { mkdirs() }.parentFile
		File(resDir, "values/strings.xml").writeText(
			"<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"fresh\">Fresh</string>\n</resources>\n",
		)
		val manifest =
			File(tempDir, "AndroidManifest.xml").apply {
				writeText(
					"<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"demo.app.debug\">\n" +
						"\t<application android:label=\"@string/app_name\" />\n</manifest>\n",
				)
			}
		val source =
			File(tempDir, "src/Use.kt").apply {
				parentFile.mkdirs()
				writeText("package demo.app\n\nconst val FRESH = R.string.fresh\n")
			}

		val relink = service.relink(RelinkRequest(2, listOf(resDir.absolutePath), manifest.absolutePath, namespace = "demo.app"))
		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))

		assertThat(relink.ok).isTrue()
		assertThat(compile.diagnostics).isEmpty()
		assertThat(compile.ok).isTrue()
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a fresh configure drops the previous session's generated R and the ids its relinks assigned`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val freshId = relinkStrings("fresh")
		val source = readsFresh()

		// A new configure means a new proxy app build, whose ids may differ: a constant inlined
		// from the old session's R, or an id carried from its relinks, would name the wrong resource.
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))
		val relinkedFreshId = relinkStrings("apple", "fresh")

		assertThat(compile.ok).isFalse()
		// The fixture's classpath has no build R.jar, so with the generated R gone R itself is unresolved.
		assertThat(compile.diagnostics.joinToString { it.message }).contains("Unresolved reference 'R'")
		assertThat(relinkedFreshId).isNotEqualTo(freshId)
	}

	/**
	 * ADFA-5426: a respawn re-sends configure against the baseline the dead daemon ran on. Code
	 * deployed before the death inlined the generated R's ids, so the new daemon must keep that R
	 * for the recovery compile and keep every id the session's relinks assigned.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a respawn against the same baseline keeps the generated R and the ids its relinks assigned`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val freshId = relinkStrings("fresh")
		val source = readsFresh()

		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, sameBaseline = true)
		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))
		val relinkedFreshId = relinkStrings("apple", "fresh")

		assertThat(compile.diagnostics).isEmpty()
		assertThat(compile.ok).isTrue()
		assertThat(relinkedFreshId).isEqualTo(freshId)
	}

	/**
	 * ADFA-5426: the generated R shadows the build's for the rest of the session, so it must keep
	 * the build's non-final ids non-final, or Quick Build deploys a `const val` the next Gradle
	 * build rejects.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `an id the build's R declares non-final stays non-final after a relink`() {
		val buildR = File(tempDir, "build-r")
		val buildSymbols = File(tempDir, "build-R.txt").apply { writeText("int string app_name 0x7f0e0001\n") }
		RClassGenerator.generate(buildSymbols, "demo.app", BuildR(mapOf("string/app_name" to false)), buildR)
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, classpath = listOf(TestSdk.kotlinStdlib(), buildR))
		relinkStrings("app_name", "fresh")
		val source =
			File(tempDir, "src/Use.kt").apply {
				parentFile.mkdirs()
				writeText("package demo.app\n\nconst val NAME = R.string.app_name\n")
			}

		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))

		assertThat(compile.ok).isFalse()
		assertThat(compile.diagnostics.joinToString { it.message }).contains("constant")
	}

	/**
	 * ADFA-5426: a daemon killed between the renames that swap a regenerated R in leaves no R in
	 * place and a fully written one beside it. The respawn keeps the session's R, so it must
	 * finish that swap rather than keep an empty dir.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a respawn finishes an R swap the dead daemon was killed in`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		relinkStrings("fresh")
		val rClasses = File(tempDir, "out/r-classes")
		check(rClasses.renameTo(RClassGenerator.stagingDir(rClasses)))
		val source = readsFresh()

		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, sameBaseline = true)
		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))

		assertThat(compile.diagnostics).isEmpty()
		assertThat(compile.ok).isTrue()
	}

	/**
	 * ADFA-5426: a relink rewrites the generated R between compiles, as an uninterrupted session
	 * does without losing its incremental caches, so a respawn after one must keep them too.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a respawn after a relink keeps the compiler's incremental caches`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		relinkStrings("fresh")
		val source = readsFresh()
		check(service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath))).ok)
		val shrunkSnapshot = File(tempDir, "out/shrunk-classpath-snapshot.bin")
		check(shrunkSnapshot.isFile) { "fixture compile left no shrunk snapshot" }

		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, sameBaseline = true)

		assertThat(shrunkSnapshot.isFile).isTrue()
	}

	/**
	 * ADFA-5426: the deferred `generateSources` reruns AGP's resource link mid-session, which
	 * rewrites `stableIds.txt` in place; without stable ids it renumbers every resource. The
	 * installed APK still uses the ids the proxy app build gave, so every relink must pin those.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a relink pins the ids the proxy app build gave, not a later rewrite of its stable ids`() {
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!)
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("demo.app:string/fresh = 0x7f010003\n") }
		check(relinkStrings("fresh", stableIds = stableIds) == "0x7f010003")

		stableIds.writeText("demo.app:string/fresh = 0x7f010007\n")

		assertThat(relinkStrings("fresh", stableIds = stableIds)).isEqualTo("0x7f010003")
	}

	/**
	 * ADFA-5426: that mid-session build also rewrites the build's R, listing a resource the
	 * session added as its own non-final id. The installed APK's R still lacks it, so a respawn
	 * must keep generating it as a constant.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a respawn reads the build's R as the proxy app build left it, not a later rewrite`() {
		val buildR = File(tempDir, "build-r")
		val buildSymbols = File(tempDir, "build-R.txt").apply { writeText("int string app_name 0x7f0e0001\n") }
		RClassGenerator.generate(buildSymbols, "demo.app", BuildR(mapOf("string/app_name" to false)), buildR)
		val classpath = listOf(TestSdk.kotlinStdlib(), buildR)
		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, classpath = classpath)
		relinkStrings("app_name", "fresh")
		buildSymbols.writeText("int string app_name 0x7f0e0001\nint string fresh 0x7f0e0002\n")
		RClassGenerator.generate(buildSymbols, "demo.app", BuildR(mapOf("string/app_name" to false, "string/fresh" to false)), buildR)
		val source = readsFresh()

		configure(aapt2 = TestSdk.aapt2()!!, androidJar = TestSdk.androidJar()!!, classpath = classpath, sameBaseline = true)
		relinkStrings("app_name", "fresh")
		val compile = service.compile(CompileRequest(3, listOf(source.absolutePath), listOf(source.absolutePath)))

		assertThat(compile.diagnostics).isEmpty()
		assertThat(compile.ok).isTrue()
	}

	/**
	 * ADFA-5426: a fresh configure means a new proxy app build, so a generated R the previous
	 * session left first on the classpath would shadow the new build's R with old ids.
	 */
	@Test
	fun `a configure that cannot delete the previous session's R fails`() {
		configure()
		val symbols = File(tempDir, "R.txt").apply { writeText("int string app_name 0x7f0e0001\n") }
		RClassGenerator.generate(symbols, "demo.app", BuildR(), File(tempDir, "out/r-classes"))

		assertConfigureFailsWhileStuck(File(tempDir, "out/r-classes/demo/app"), File(tempDir, "out/r-classes"))
	}

	/** ADFA-5426: ids carried from the previous proxy app build would pin the next relink to them. */
	@Test
	fun `a configure that cannot delete the ids the previous session's relinks assigned fails`() {
		configure()
		val stuckDir = File(tempDir, "out/res").apply { mkdirs() }
		File(stuckDir, "emitted-ids.txt").writeText("demo.app:string/fresh = 0x7f010003\n")

		assertConfigureFailsWhileStuck(stuckDir, File(stuckDir, "emitted-ids.txt"))
	}

	@Test
	fun `configure accepts session-fixed compiler plugins that exist on disk`() {
		// The jar's content is irrelevant at configure time - only existence is validated;
		// a MISSING plugin path must fail configure like any other missing input.
		configure(compilerPlugins = listOf(TestSdk.kotlinStdlib().absolutePath))

		val missing =
			service.configure(
				ConfigureRequest(
					id = 9,
					projectRoot = tempDir.absolutePath,
					classpath = emptyList(),
					outDir = File(tempDir, "out").absolutePath,
					aapt2 = TestSdk.kotlinStdlib().absolutePath,
					d8Jar = TestSdk.kotlinStdlib().absolutePath,
					androidJar = TestSdk.kotlinStdlib().absolutePath,
					compilerPlugins = listOf(File(tempDir, "no-such-plugin.jar").absolutePath),
				),
			)

		assertThat(missing.ok).isFalse()
		assertThat(missing.diagnostics.single().message).contains("no-such-plugin.jar")
	}

	@Test
	fun `a configure that throws does not release the live session's tools`() {
		// A session's tools are released only once its replacement exists. Releasing first
		// stranded the still-installed session with a closed r8 class loader and a finished
		// compilation project - and the damage is LATENT, because a closed URLClassLoader still
		// serves the classes it already loaded, so it surfaces later as a NoClassDefFoundError
		// from inside d8 rather than at the close. The ordering is therefore asserted directly.
		val lines = mutableListOf<String>()
		val loggingService = DaemonService(log = { lines += it })
		try {
			configure(service = loggingService)
			val source = File(tempDir, "Hello.kt").apply { writeText("package demo\n\nfun hello() = \"hi\"\n") }
			val compile = { id: Long ->
				loggingService.compile(CompileRequest(id, listOf(source.absolutePath), listOf(source.absolutePath)))
			}
			check(compile(2).ok) { "fixture compile failed" }
			// A classpath entry that exists but is not a zip: passes configure's existence check,
			// then throws inside classpath snapshotting - the realistic corrupt-AAR shape.
			val corruptJar = File(tempDir, "corrupt.jar").apply { writeText("not a jar") }

			val reconfigure =
				runCatching {
					loggingService.configure(
						ConfigureRequest(
							id = 3,
							projectRoot = tempDir.absolutePath,
							classpath = listOf(corruptJar.absolutePath),
							outDir = File(tempDir, "out").absolutePath,
							aapt2 = TestSdk.kotlinStdlib().absolutePath,
							d8Jar = TestSdk.kotlinStdlib().absolutePath,
							androidJar = TestSdk.kotlinStdlib().absolutePath,
						),
					)
				}

			// Assert the THROWING path specifically: an ok:false return exercises none of this, so
			// the test would quietly stop covering the bug if snapshotting ever stopped throwing.
			assertThat(reconfigure.isFailure).isTrue()
			assertThat(lines.none { it.contains("released the previous session") }).isTrue()
			assertThat(compile(4).ok).isTrue()
			// A re-configure that SUCCEEDS must still release, or the leak this guards is real in
			// the other direction.
			configure(service = loggingService)
			assertThat(lines.any { it.contains("released the previous session") }).isTrue()
		} finally {
			// Local to this test, so the @AfterEach hook does not reach it.
			loggingService.shutdown()
		}
	}

	@Test
	fun `shutdown releases the session and is safe to repeat`() {
		configure()

		service.shutdown()
		service.shutdown()

		val response = service.compile(CompileRequest(2, emptyList(), emptyList()))
		assertThat(response.ok).isFalse()
		assertThat(response.diagnostics.single().message).contains("not configured")
	}

	@Test
	fun `the default logger writes session lines to stderr, not stdout`() {
		// Stdout is protocol-only (README): a stray log line there would corrupt the
		// stream. The default log sink must therefore be stderr.
		val defaultLogService = DaemonService()
		val originalOut = System.out
		val originalErr = System.err
		val capturedOut = java.io.ByteArrayOutputStream()
		val capturedErr = java.io.ByteArrayOutputStream()
		try {
			System.setOut(java.io.PrintStream(capturedOut, true, "UTF-8"))
			System.setErr(java.io.PrintStream(capturedErr, true, "UTF-8"))
			val response =
				defaultLogService.configure(
					ConfigureRequest(
						id = 1,
						projectRoot = tempDir.absolutePath,
						classpath = emptyList(),
						outDir = File(tempDir, "out").absolutePath,
						aapt2 = TestSdk.kotlinStdlib().absolutePath,
						d8Jar = TestSdk.kotlinStdlib().absolutePath,
						androidJar = TestSdk.kotlinStdlib().absolutePath,
					),
				)
			assertThat(response.ok).isTrue()
		} finally {
			System.setOut(originalOut)
			System.setErr(originalErr)
			// This one is local to the test, so the @AfterEach above does not reach it.
			defaultLogService.shutdown()
		}
		assertThat(capturedOut.toString("UTF-8")).isEmpty()
		// Asserting stderr received the line is what makes this a logging test: without
		// it, deleting the logging entirely would still pass "nothing on stdout".
		assertThat(capturedErr.toString("UTF-8")).contains("configure")
	}

	@Test
	fun `a blank stableIds is unsupplied, not a file named by the daemon's working directory`() {
		// configure blank-normalises its tool paths; without the same treatment here a
		// `"stableIds": ""` becomes File(""), whose isFile is false, and the relink hard-fails
		// naming a directory the caller never configured.
		configure()
		val resDir = File(tempDir, "res/values").apply { mkdirs() }.parentFile
		File(resDir, "values/strings.xml").writeText("<resources />")
		val manifest = File(tempDir, "AndroidManifest.xml").apply { writeText("<manifest />") }

		val response =
			service.relink(RelinkRequest(4, listOf(resDir.absolutePath), manifest.absolutePath, stableIds = ""))

		// The stdlib stand-in for aapt2 cannot execute, so the relink still fails - but on the
		// tool, not on a stable-ids path the caller never named.
		assertThat(response.ok).isFalse()
		assertThat(response.diagnostics.none { it.message.contains("stable-ids") }).isTrue()
	}
}
