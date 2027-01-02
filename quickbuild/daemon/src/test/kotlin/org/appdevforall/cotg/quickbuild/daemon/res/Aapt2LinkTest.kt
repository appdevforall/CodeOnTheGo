package org.appdevforall.cotg.quickbuild.daemon.res

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.cotg.quickbuild.daemon.TestSdk
import org.appdevforall.cotg.quickbuild.protocol.Diagnostic
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Per-call ceiling for the test's own aapt2 spawns. A compile or dump of these few-file fixtures
 * takes well under a second on a host, so this only ever fires for a wedged binary.
 */
private const val AAPT2_CEILING_MILLIS = 60_000L

/**
 * The guard is per-method, not per-class: only the tests that actually shell out to aapt2 need a
 * real SDK. The argument-assembly and reset-guard tests below run fake or absent binaries, so a
 * host without an Android SDK must still execute them.
 */
class Aapt2LinkTest {
	@TempDir
	lateinit var tempDir: File

	private lateinit var resDir: File
	private lateinit var manifest: File
	private lateinit var workDir: File

	@BeforeEach
	fun setUp() {
		resDir = File(tempDir, "res/values").apply { mkdirs() }.parentFile
		workDir = File(tempDir, "work").apply { mkdirs() }
		manifest =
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
	}

	private fun writeStrings(content: String) {
		File(resDir, "values/strings.xml").writeText(content)
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink produces a resources arsc from a valid res tree`() {
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Quick Build Demo</string>
			</resources>
			""".trimIndent(),
		)
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Success::class.java)
		val apk = (result as Aapt2Link.Result.Success).resourceApk
		assertThat(apk.length()).isGreaterThan(0)
		ZipFile(apk).use { zip -> assertThat(zip.getEntry("resources.arsc")).isNotNull() }
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relinked apk carries file-backed resources, not just the arsc table`() {
		// A drawable XML has no useful value inside resources.arsc alone - the runtime needs the
		// actual zip entry to resolve it. Ship only the table and ANY file-backed resource (even
		// one the edit never touched, e.g. an adaptive-icon mipmap XML) fails to resolve on the
		// next activity recreate.
		File(resDir, "drawable").mkdirs()
		File(resDir, "drawable/plain_shape.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="oval" />
			""".trimIndent(),
		)
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Quick Build Demo</string>
			</resources>
			""".trimIndent(),
		)
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Success::class.java)
		val apk = (result as Aapt2Link.Result.Success).resourceApk
		ZipFile(apk).use { zip ->
			assertThat(zip.getEntry("resources.arsc")).isNotNull()
			assertThat(zip.getEntry("res/drawable/plain_shape.xml")).isNotNull()
		}
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink twice in the same work dir succeeds (full recompile each time)`() {
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">First</string>
			</resources>
			""".trimIndent(),
		)
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)
		assertThat(link.relink(listOf(resDir), manifest, workDir))
			.isInstanceOf(Aapt2Link.Result.Success::class.java)

		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Second</string>
			</resources>
			""".trimIndent(),
		)
		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Success::class.java)
	}

	@Test
	fun `a compiled dir that cannot be cleared fails the relink instead of linking stale flat files`() {
		// relink globs every .flat in res-compiled, so a leftover a failed deleteRecursively
		// leaves behind would be swept into the link as a stale resource. POSIX: deleting a file
		// needs write permission on its directory, so a read-only subdir makes the reset fail with
		// entries still present. This fails before any aapt2 run, which both lets the binaries be
		// fakes and pins the failure to the reset guard rather than a "failed to run" diagnostic.
		val stuckDir = File(workDir, "res-compiled/stuck").apply { mkdirs() }
		File(stuckDir, "leftover.arsc.flat").writeText("stale")
		assertThat(stuckDir.setWritable(false)).isTrue()
		try {
			val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

			val result = link.relink(listOf(resDir), manifest, workDir)

			assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
			val diagnostics = (result as Aapt2Link.Result.Failed).diagnostics
			assertThat(diagnostics).isNotEmpty()
			assertThat(diagnostics.any { it.severity == Diagnostic.Severity.ERROR }).isTrue()
			assertThat(diagnostics.any { it.message.contains("failed to clear compiled-resource dir") }).isTrue()
			assertThat(diagnostics.any { it.message.contains(File(workDir, "res-compiled").absolutePath) }).isTrue()
		} finally {
			stuckDir.setWritable(true)
		}
	}

	@Test
	fun `an uncreatable compiled dir fails the relink with a message naming the dir`() {
		// A read-only work dir: nothing to clear (deleteRecursively of a nonexistent path
		// reports success), but mkdirs() cannot create res-compiled - so there is no usable
		// dir for aapt2 compile to write into. Ignoring the mkdirs() return would let aapt2
		// fail later with a less actionable error.
		val readOnlyWorkDir = File(tempDir, "ro-work").apply { mkdirs() }
		assertThat(readOnlyWorkDir.setWritable(false)).isTrue()
		try {
			val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

			val result = link.relink(listOf(resDir), manifest, readOnlyWorkDir)

			assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
			val diagnostics = (result as Aapt2Link.Result.Failed).diagnostics
			assertThat(diagnostics.any { it.message.contains("failed to create compiled-resource dir") }).isTrue()
			assertThat(diagnostics.any { it.message.contains(File(readOnlyWorkDir, "res-compiled").absolutePath) }).isTrue()
		} finally {
			readOnlyWorkDir.setWritable(true)
		}
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `malformed resource xml fails with error diagnostics, not a throw`() {
		writeStrings("<resources><string name=\"app_name\">unclosed")
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
		val diagnostics = (result as Aapt2Link.Result.Failed).diagnostics
		assertThat(diagnostics).isNotEmpty()
		assertThat(diagnostics.any { it.severity == Diagnostic.Severity.ERROR }).isTrue()
	}

	@Test
	fun `a missing aapt2 binary fails with a message, not a throw`() {
		// Fails in the compile phase, before android.jar is ever named, so a fake jar path keeps
		// this runnable on a host with no SDK.
		writeStrings("<resources />")
		val link = Aapt2Link(File(tempDir, "no-such-aapt2"), File(tempDir, "android.jar"))

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
	}

	// aapt2's declaration-order type-index assignment shifts when a whole resource TYPE the real
	// proxy app build produced (e.g. a library-injected `bool`) is absent from a relink's narrower
	// res tree - the manifest, compiled once against the baseline table, then decodes its numeric
	// ids against the WRONG type. `--stable-ids` pins ids to the baseline regardless. No real
	// toolchain needed: `buildLinkArguments` is pure argument assembly, unlike `relink` itself.

	@Test
	fun `link arguments carry --stable-ids when the file exists`() {
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("mipmap:ic_launcher = 0x7f040000") }
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = stableIds,
			)

		assertThat(arguments).containsAtLeast("--stable-ids", stableIds.absolutePath).inOrder()
	}

	@Test
	fun `link arguments omit --stable-ids when the file is null`() {
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = null,
			)

		assertThat(arguments).doesNotContain("--stable-ids")
	}

	@Test
	fun `link arguments omit --stable-ids when the file does not exist`() {
		// Defense in depth only: relink() rejects a named-but-missing stable-ids file before
		// argument assembly (see Aapt2LinkEdgeTest), so this arm never runs an unpinned link.
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = File(tempDir, "no-such-stableIds.txt"),
			)

		assertThat(arguments).doesNotContain("--stable-ids")
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink with a stable-ids mapping keeps a pinned resource at its baseline id`() {
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Quick Build Demo</string>
			</resources>
			""".trimIndent(),
		)
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		// Baseline link (no stable-ids): discover the real id aapt2 assigns app_name so this
		// test pins it to something ELSE, proving --stable-ids actually overrides the
		// default assignment rather than merely matching it by coincidence.
		val baselineResult = link.relink(listOf(resDir), manifest, File(workDir, "baseline").apply { mkdirs() })
		assertThat(baselineResult).isInstanceOf(Aapt2Link.Result.Success::class.java)
		val baselineId = dumpResourceId((baselineResult as Aapt2Link.Result.Success).resourceApk, "string/app_name")
		assertThat(baselineId).isNotNull()

		val pinnedId = "0x7f0199fe"
		assertThat(pinnedId).isNotEqualTo(baselineId)
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("demo.quickbuild:string/app_name = $pinnedId") }

		val pinnedWorkDir = File(workDir, "pinned").apply { mkdirs() }
		val pinnedResult = link.relink(listOf(resDir), manifest, pinnedWorkDir, stableIds = stableIds)

		assertThat(pinnedResult).isInstanceOf(Aapt2Link.Result.Success::class.java)
		val apk = (pinnedResult as Aapt2Link.Result.Success).resourceApk
		assertThat(dumpResourceId(apk, "string/app_name")).isEqualTo(pinnedId)
	}

	/**
	 * ADFA-5426. Code compiled after a relink carries each new id as a constant, so a resource the
	 * session added must keep its id for the rest of the session. aapt2 numbers a type's entries
	 * by name, so without feeding its own assignments forward, adding `apple` would move `zebra`.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a resource added mid-session keeps its id when a later relink adds one that sorts before it`() {
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("demo.quickbuild:string/app_name = 0x7f010000\n") }
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)
		writeStrings(
			"<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"zebra\">Z</string>\n</resources>\n",
		)
		val first = link.relink(listOf(resDir), manifest, workDir, stableIds = stableIds) as Aapt2Link.Result.Success
		val zebraId = dumpResourceId(first.resourceApk, "string/zebra")
		assertThat(zebraId).isNotNull()

		writeStrings(
			"<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"apple\">A</string>\n" +
				"\t<string name=\"zebra\">Z</string>\n</resources>\n",
		)
		val second = link.relink(listOf(resDir), manifest, workDir, stableIds = stableIds) as Aapt2Link.Result.Success

		assertThat(dumpResourceId(second.resourceApk, "string/zebra")).isEqualTo(zebraId)
		assertThat(dumpResourceId(second.resourceApk, "string/app_name")).isEqualTo("0x7f010000")
	}

	/**
	 * ADFA-5426. Unedited code may still inline a deleted resource's id, so a resource added on a
	 * later save must not be handed it. The deleted resource keeps its id because aapt2 re-emits
	 * every entry it was pinned to, its resource gone or not.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `a resource deleted mid-session does not give its id to one a later relink adds`() {
		val stableIds = File(tempDir, "stableIds.txt").apply { writeText("demo.quickbuild:string/app_name = 0x7f010000\n") }
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)
		writeStrings("<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"fresh\">F</string>\n</resources>\n")
		val first = link.relink(listOf(resDir), manifest, workDir, stableIds = stableIds) as Aapt2Link.Result.Success
		val freshId = dumpResourceId(first.resourceApk, "string/fresh")
		assertThat(freshId).isNotNull()
		writeStrings("<resources>\n\t<string name=\"app_name\">Demo</string>\n</resources>\n")
		check(link.relink(listOf(resDir), manifest, workDir, stableIds = stableIds) is Aapt2Link.Result.Success)

		writeStrings("<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"banner\">B</string>\n</resources>\n")
		val third = link.relink(listOf(resDir), manifest, workDir, stableIds = stableIds) as Aapt2Link.Result.Success

		assertThat(dumpResourceId(third.resourceApk, "string/banner")).isNotEqualTo(freshId)
	}

	/**
	 * A fake aapt2 whose compile succeeds and whose link writes half an id line to its
	 * `--emit-ids` path before failing, as a link the watchdog or a low-memory kill cut short does.
	 */
	private fun aapt2KilledMidEmit(): File =
		File(tempDir, "aapt2-killed").apply {
			writeText(
				"#!/bin/sh\n[ \"$1\" = compile ] && exit 0\n" +
					"while [ $# -gt 0 ]; do [ \"$1\" = --emit-ids ] && printf 'demo.quickbuild:string/fre' > \"$2\"; shift; done\n" +
					"echo 'error: killed' >&2\nexit 1\n",
			)
			setExecutable(true)
		}

	/** ADFA-5426. The next relink pins only what the carried ids hold, so a cut-short link must not touch them. */
	@Test
	fun `a link cut short leaves the ids earlier relinks carried whole`() {
		val carried = File(workDir, "emitted-ids.txt").apply { writeText("demo.quickbuild:string/fresh = 0x7f010001\n") }
		val link = Aapt2Link(aapt2KilledMidEmit(), File(tempDir, "android.jar"))

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
		assertThat(carried.readText()).isEqualTo("demo.quickbuild:string/fresh = 0x7f010001\n")
	}

	/** ADFA-5426. Skipping a damaged line would unpin its resource, letting aapt2 move an inlined id. */
	@Test
	fun `a carried id line that does not parse fails the relink`() {
		File(workDir, "emitted-ids.txt").writeText("demo.quickbuild:string/fre")
		val link = Aapt2Link(aapt2KilledMidEmit(), File(tempDir, "android.jar"))

		val result = link.relink(listOf(resDir), manifest, workDir)

		assertThat(result).isInstanceOf(Aapt2Link.Result.Failed::class.java)
		assertThat((result as Aapt2Link.Result.Failed).diagnostics.single().message).contains("unreadable stable id")
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink writes the symbol table R is generated from, with the ids it linked`() {
		writeStrings("<resources>\n\t<string name=\"app_name\">Demo</string>\n\t<string name=\"fresh\">F</string>\n</resources>\n")
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		val result = link.relink(listOf(resDir), manifest, workDir) as Aapt2Link.Result.Success

		val freshId = dumpResourceId(result.resourceApk, "string/fresh")
		assertThat(result.textSymbols.readLines()).contains("int string fresh $freshId")
	}

	// A relink of the project's own res/ alone can't resolve a resource a dependency AAR provides
	// (e.g. Material3's Theme.Material3.DayNight.NoActionBar), so the daemon feeds pre-compiled
	// library-resource units back in as `-R` overlays.

	@Test
	fun `link arguments carry library resources as -R overlays, ordered before the project's own compile`() {
		val libraryResource = File(tempDir, "merged_res/values_values.arsc.flat")
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))
		val projectFlat = File(tempDir, "compiled/values_strings.arsc.flat")

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = listOf(projectFlat),
				stableIds = null,
				libraryResources = listOf(libraryResource),
			)

		// Every resource input is `-R` (no bare positional) - see Aapt2Link's KDoc for why
		// bare positional would silently lose to any `-R`, regardless of order.
		val rIndices = arguments.withIndex().filter { it.value == "-R" }.map { it.index }
		assertThat(rIndices).hasSize(2)
		assertThat(arguments[rIndices[0] + 1]).isEqualTo(libraryResource.absolutePath)
		assertThat(arguments[rIndices[1] + 1]).isEqualTo(projectFlat.absolutePath)
		// The project's own fresh compile must be the LAST -R so it wins on conflict.
		assertThat(rIndices[1]).isGreaterThan(rIndices[0])
	}

	@Test
	fun `link arguments omit -R for an empty library resources list`() {
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = null,
				libraryResources = emptyList(),
			)

		assertThat(arguments).doesNotContain("-R")
	}

	// A Material/AndroidX library-resource closure runs to a few thousand -R pairs, and bionic's
	// exec argument budget is far below desktop Linux's - a long-argv link dies as an unhelpful
	// "cannot run program". Past ARGFILE_THRESHOLD inputs the arguments move into an @argfile,
	// which aapt2 expands in place.

	@Test
	fun `an input list at the threshold keeps the arguments inline`() {
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))
		val libraryResources = (1..Aapt2Link.ARGFILE_THRESHOLD).map { File(tempDir, "merged_res/r$it.arsc.flat") }

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = null,
				libraryResources = libraryResources,
			)

		assertThat(arguments.count { it == "-R" }).isEqualTo(Aapt2Link.ARGFILE_THRESHOLD)
		assertThat(arguments.filter { it.startsWith("@") }).isEmpty()
	}

	@Test
	fun `a large input list moves the resource inputs into an @argfile, order preserved`() {
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))
		val libraryResources = (1..Aapt2Link.ARGFILE_THRESHOLD).map { File(tempDir, "merged_res/r$it.arsc.flat") }
		val projectFlat = File(tempDir, "compiled/values_strings.arsc.flat")

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = listOf(projectFlat),
				stableIds = null,
				libraryResources = libraryResources,
			)

		// The flags stay inline - aapt2 expands @file into FILE paths only, and rejects flags
		// inside it with "missing required flag -o" - so only the inputs collapse, into one
		// `-R @file` next to the linked apk.
		assertThat(arguments)
			.containsAtLeast("-o", File(workDir, "linked-res.apk").absolutePath, "--manifest", manifest.absolutePath)
			.inOrder()
		val rIndices = arguments.withIndex().filter { it.value == "-R" }.map { it.index }
		assertThat(rIndices).hasSize(1)
		val argfileArgument = arguments[rIndices.single() + 1]
		assertThat(argfileArgument).startsWith("@")
		val argfile = File(argfileArgument.removePrefix("@"))
		assertThat(argfile.parentFile.absolutePath).isEqualTo(workDir.absolutePath)
		// One path per line, order preserved, the fresh flat still last so it wins on conflict.
		val lines = argfile.readLines()
		assertThat(lines).hasSize(Aapt2Link.ARGFILE_THRESHOLD + 1)
		assertThat(lines.first()).isEqualTo(libraryResources.first().absolutePath)
		assertThat(lines.last()).isEqualTo(projectFlat.absolutePath)
	}

	@Test
	fun `a resource path containing a space keeps every input inline`() {
		// The argfile format splits on whitespace and has no escape for it, so one space in
		// one path silently truncates that input and every later one. The project directory
		// reaches these paths unsanitised and the default new project is "My Application",
		// which makes this the common case rather than an odd one.
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))
		val spaced = File(tempDir, "My Application/merged_res")
		val libraryResources = (1..Aapt2Link.ARGFILE_THRESHOLD + 5).map { File(spaced, "r$it.arsc.flat") }

		val arguments =
			link.buildLinkArguments(
				linkedApk = File(workDir, "linked-res.apk"),
				manifest = manifest,
				flatFiles = emptyList(),
				stableIds = null,
				libraryResources = libraryResources,
			)

		assertThat(arguments.count { it == "-R" }).isEqualTo(libraryResources.size)
		assertThat(arguments.filter { it.startsWith("@") }).isEmpty()
		assertThat(arguments).containsAtLeastElementsIn(libraryResources.map { it.absolutePath })
	}

	@Test
	fun `the inline path clears an argfile a previous link left behind`() {
		val link = Aapt2Link(File(tempDir, "aapt2"), File(tempDir, "android.jar"))
		val stale = File(workDir, Aapt2Link.ARGFILE_NAME).apply { writeText("/stale/r1.arsc.flat") }

		link.buildLinkArguments(
			linkedApk = File(workDir, "linked-res.apk"),
			manifest = manifest,
			flatFiles = listOf(File(tempDir, "compiled/values_strings.arsc.flat")),
			stableIds = null,
			libraryResources = emptyList(),
		)

		assertThat(stale.exists()).isFalse()
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink links through an @argfile when the flat count crosses the threshold`() {
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">FRESH_EDIT</string>
			</resources>
			""".trimIndent(),
		)
		File(resDir, "drawable").mkdirs()
		repeat(Aapt2Link.ARGFILE_THRESHOLD + 1) { i ->
			File(resDir, "drawable/shape_$i.xml").writeText(
				"""
				<?xml version="1.0" encoding="utf-8"?>
				<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="oval" />
				""".trimIndent(),
			)
		}
		// A stale library copy of app_name rides along, FIRST in the argfile. If entries past
		// the first lost their -R overlay semantics (fell back to positional), the fresh edit
		// - last in the file - would lose to it, so the value assertion below pins the
		// expansion semantics, not just "aapt2 exited 0".
		val staleRes = File(tempDir, "stale-res/values").apply { mkdirs() }.parentFile
		File(staleRes, "values/strings.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">STALE_BASELINE</string>
			</resources>
			""".trimIndent(),
		)
		val staleCompileDir = File(tempDir, "stale-compiled").apply { mkdirs() }
		runAapt2("compile", "--dir", staleRes.absolutePath, "-o", staleCompileDir.absolutePath)
		val staleFlat = staleCompileDir.listFiles { file -> file.name.endsWith(".flat") }!!.single()
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		val result = link.relink(listOf(resDir), manifest, workDir, libraryResources = listOf(staleFlat))

		// The real binary accepted the argfile form and produced a whole usable apk.
		assertThat(result).isInstanceOf(Aapt2Link.Result.Success::class.java)
		assertThat(File(workDir, "link-inputs.txt").isFile).isTrue()
		val apk = (result as Aapt2Link.Result.Success).resourceApk
		ZipFile(apk).use { zip ->
			assertThat(zip.getEntry("resources.arsc")).isNotNull()
			assertThat(zip.getEntry("res/drawable/shape_0.xml")).isNotNull()
		}
		val dumped = runAapt2("dump", "resources", apk.absolutePath)
		assertThat(dumped).contains("FRESH_EDIT")
		assertThat(dumped).doesNotContain("STALE_BASELINE")
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink resolves a dependency-AAR-only style reference via libraryResources`() {
		// The project's OWN theme extends a style that ONLY a "library" declares - the
		// project's res/ never defines it, reproducing the exact BasicJ failure
		// (`style/Theme.Material3.DayNight.NoActionBar ... not found`).
		File(tempDir, "AndroidManifestTheme.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<manifest xmlns:android="http://schemas.android.com/apk/res/android"
				package="demo.quickbuild">
				<application android:label="@string/app_name" android:theme="@style/AppTheme" />
			</manifest>
			""".trimIndent(),
		)
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">Quick Build Demo</string>
				<style name="AppTheme" parent="Theme.FakeLibrary.Base" />
			</resources>
			""".trimIndent(),
		)
		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)

		// Baseline: without any library resources, the parent style doesn't exist -
		// reproduces the library-resource failure.
		val unfixed =
			link.relink(
				listOf(resDir),
				File(tempDir, "AndroidManifestTheme.xml"),
				File(workDir, "unfixed").apply { mkdirs() },
			)
		assertThat(unfixed).isInstanceOf(Aapt2Link.Result.Failed::class.java)
		assertThat((unfixed as Aapt2Link.Result.Failed).diagnostics.any { it.message.contains("Theme.FakeLibrary.Base") }).isTrue()

		// A separate "library" res tree, compiled independently (simulating merged_res /
		// a compiled-dependency-resources unit) and fed back in via libraryResources.
		val libraryRes = File(tempDir, "library-res/values").apply { mkdirs() }.parentFile
		File(libraryRes, "values/lib_styles.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<style name="Theme.FakeLibrary.Base" parent="android:Theme.Material.Light" />
			</resources>
			""".trimIndent(),
		)
		val libraryCompileDir = File(tempDir, "library-compiled").apply { mkdirs() }
		runAapt2("compile", "--dir", libraryRes.absolutePath, "-o", libraryCompileDir.absolutePath)
		val libraryFlat = libraryCompileDir.listFiles { file -> file.name.endsWith(".flat") }?.singleOrNull()
		assertThat(libraryFlat).isNotNull()

		val fixed =
			link.relink(
				listOf(resDir),
				File(tempDir, "AndroidManifestTheme.xml"),
				File(workDir, "fixed").apply { mkdirs() },
				libraryResources = listOf(libraryFlat!!),
			)

		assertThat(fixed).isInstanceOf(Aapt2Link.Result.Success::class.java)
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#aapt2ToolchainAvailable")
	fun `relink resolves a fresh project edit over a stale libraryResources copy of the same resource`() {
		// If the project's own fresh compile were bare positional instead of -R, a stale
		// merged_res copy of the SAME resource would win over the live edit. Verified
		// empirically (real aapt2) that -R always beats positional regardless of order, so
		// both flatFiles and libraryResources must be -R with flatFiles LAST.
		writeStrings(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">FRESH_EDIT</string>
			</resources>
			""".trimIndent(),
		)
		val staleRes = File(tempDir, "stale-res/values").apply { mkdirs() }.parentFile
		File(staleRes, "values/strings.xml").writeText(
			"""
			<?xml version="1.0" encoding="utf-8"?>
			<resources>
				<string name="app_name">STALE_BASELINE</string>
			</resources>
			""".trimIndent(),
		)
		val staleCompileDir = File(tempDir, "stale-compiled").apply { mkdirs() }
		runAapt2("compile", "--dir", staleRes.absolutePath, "-o", staleCompileDir.absolutePath)
		val staleFlat = staleCompileDir.listFiles { file -> file.name.endsWith(".flat") }!!.single()

		val link = Aapt2Link(TestSdk.aapt2()!!, TestSdk.androidJar()!!)
		val result = link.relink(listOf(resDir), manifest, workDir, libraryResources = listOf(staleFlat))

		assertThat(result).isInstanceOf(Aapt2Link.Result.Success::class.java)
		val apk = (result as Aapt2Link.Result.Success).resourceApk
		val dumped = runAapt2("dump", "resources", apk.absolutePath)
		assertThat(dumped).contains("FRESH_EDIT")
		assertThat(dumped).doesNotContain("STALE_BASELINE")
	}

	/** Runs `aapt2 dump resources` and pulls the `resId` hex value for one `type/name` entry. */
	private fun dumpResourceId(
		apk: File,
		typeSlashName: String,
	): String? {
		val output = runAapt2("dump", "resources", apk.absolutePath)
		// aapt2 dump resources prints e.g.: "resource 0x7f010000 string/app_name: ..."
		val line = output.lineSequence().firstOrNull { it.trim().endsWith(typeSlashName) || it.contains(" $typeSlashName:") }
		return Regex("""0x[0-9a-fA-F]{8}""").find(line ?: return null)?.value
	}

	/**
	 * Runs the host aapt2 with [args] and returns its merged stdout and stderr, failing the test
	 * unless it exits 0 within [AAPT2_CEILING_MILLIS].
	 *
	 * The output is read to EOF before waitFor: aapt2 blocks on a full pipe, and the output is
	 * the only diagnostic. That read is also why the ceiling needs its own thread - a child that
	 * hangs with its pipe open hangs the read, not the wait - so, as in the production watchdog,
	 * a second thread kills the child at the deadline and the kill is what ends the read.
	 */
	private fun runAapt2(vararg args: String): String {
		val process =
			ProcessBuilder(TestSdk.aapt2()!!.absolutePath, *args)
				.redirectErrorStream(true)
				.start()
		val timedOut = AtomicBoolean(false)
		val watchdog =
			thread(isDaemon = true) {
				Aapt2Link.watchdogTimedOut(process, AAPT2_CEILING_MILLIS) { timedOut.set(true) }
			}
		val output = process.inputStream.bufferedReader().use { it.readText() }
		val exitCode = process.waitFor()
		watchdog.join()
		val command = "aapt2 " + args.joinToString(" ")
		if (timedOut.get()) {
			assertWithMessage("$command killed after $AAPT2_CEILING_MILLIS ms; output so far:\n$output").fail()
		}
		assertWithMessage("$command exited $exitCode:\n$output").that(exitCode).isEqualTo(0)
		return output
	}
}
