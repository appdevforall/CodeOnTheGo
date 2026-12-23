package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.gradle.sqlite.ProcessResult
import org.appdevforall.codeonthego.gradle.sqlite.requireEnvironment
import org.appdevforall.codeonthego.gradle.sqlite.runBounded
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_DEBUGGER_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_DEBUGGER_ENABLED
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_SQLITE_REWRITE_RUNTIME_AAR
import org.appdevforall.codeonthego.utils.FileProvider
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The release-APK guard (ADFA-7138): an app that opted into the SQLite debugger gets it in its debuggable
 * variants only. Builds the sample app's minified release and its debug variant with the real debugger,
 * rewrite runtime and requery AARs, and runs scripts/check-release-apk-no-sqlite-debugger.sh on both APKs.
 *
 * The debug APK is the control: it must fail the check, which shows the check still sees the debugger the
 * AAR brings. R8 renames and drops classes in a release, so the dex grep of the script can miss them; the
 * manifest provider and libsqlitedbg.so are what the control requires to fail.
 *
 * Run by the sqliteReleaseApkTest task, which builds the AARs and passes their paths. Run without an AAR's path, as
 * from an IDE, it skips with a message, and fails instead when the environment variable CI is set (requireEnvironment).
 */
class SqliteReleaseApkTest {
	private fun aar(name: String): File {
		val path = System.getProperty("cogo.test.sqlite.${name}Aar")
		requireEnvironment(path != null && File(path).isFile, "the $name AAR: run the :gradle-plugin:sqliteReleaseApkTest task")
		return File(path!!)
	}

	private val script get() = FileProvider.projectRoot().resolve("scripts/check-release-apk-no-sqlite-debugger.sh").toFile()

	private fun checkApk(apk: File): ProcessResult {
		assertWithMessage("APK not built").that(apk.isFile).isTrue()
		val result = runBounded(listOf("bash", script.path, apk.path), timeoutSeconds = 60)
		println("${apk.name}: exit ${result.exitCode}\n${result.output}")
		return result
	}

	@Test
	fun `an opted-in app's release APK carries no SQLite debugger, and its debug APK fails the check`(
		@TempDir dir: File,
	) {
		val debuggerAar = aar("debugger")
		val rewriteRuntimeAar = aar("rewriteRuntime")
		val requeryAar = aar("requery")

		// compileSdk: the platform CI's flox environment installs. requery comes from libs/ in a real app.
		val project =
			copySampleProject(
				dir,
				"""
				android { compileSdk = 36 }
				dependencies { implementation(files("${requeryAar.invariantSeparatorsPath}")) }
				""".trimIndent(),
			)
		// R8 does not fit in the fixture's 512m daemon
		project.resolve("gradle.properties").toFile().appendText("\norg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8\n")

		val result =
			buildProject(task = ":app:assembleDemoRelease", projectDir = project, configureArgs = {
				it += ":app:assembleDemoDebug"
				it += "-P$PROPERTY_SQLITE_DEBUGGER_ENABLED=true"
				it += "-P$PROPERTY_SQLITE_DEBUGGER_AAR=${debuggerAar.absolutePath}"
				it += "-P$PROPERTY_SQLITE_REWRITE_RUNTIME_AAR=${rewriteRuntimeAar.absolutePath}"
			})

		// The release is a real opted-in build: its classpath check accepts requery's AAR as a file dependency,
		// and it is rewritten, then minified
		assertThat(result.task(":app:checkDemoReleaseSqliteRewriteClasspath")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
		assertThat(result.task(":app:transformDemoReleaseClassesWithAsm")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
		assertThat(result.task(":app:minifyDemoReleaseWithR8")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
		assertThat(result.output).contains("Adding SQLite debugger dependency to variant 'demoDebug' of project ':app'")

		val apks = project.resolve("app/build/outputs/apk/demo").toFile()
		val release = checkApk(File(apks, "release/app-demo-release-unsigned.apk"))
		assertWithMessage(release.output).that(release.exitCode).isEqualTo(0)
		assertThat(release.output).contains("OK: no SQLite debugger found")

		val debug = checkApk(File(apks, "debug/app-demo-debug.apk"))
		assertWithMessage(debug.output).that(debug.exitCode).isEqualTo(1)
		assertThat(debug.output).contains("FAIL: manifest declares provider org.appdevforall.sqlitedebugger.DebuggerStartup")
		assertThat(debug.output).containsMatch("FAIL: native library lib/[^/]+/libsqlitedbg\\.so")
	}

	/**
	 * The script on a manifest whose `<queries>` lists [queried], given as aapt2's xmltree output by a stand-in aapt2,
	 * so it needs neither the SDK nor the AARs.
	 */
	private fun checkQueries(
		dir: File,
		queried: String,
	): ProcessResult {
		val xmltree =
			File(dir, "xmltree-$queried.txt").apply {
				// aapt2 indents with spaces, two per level, which the script reads; a raw string here would be reindented
				writeText(
					listOf(
						"N: android=http://schemas.android.com/apk/res/android (line=2)",
						"  E: manifest (line=2)",
						"    A: package=\"p.app\" (Raw: \"p.app\")",
						"    E: queries (line=5)",
						"      E: package (line=6)",
						"        A: http://schemas.android.com/apk/res/android:name(0x01010003)=\"$queried\" (Raw: \"$queried\")",
						"    E: application (line=8)",
					).joinToString("\n", postfix = "\n"),
				)
			}
		val aapt2 =
			File(dir, "aapt2-$queried").apply {
				writeText("#!/usr/bin/env bash\ncat '${xmltree.path}'\n")
				setExecutable(true)
			}
		val apk = File(dir, "app-$queried.apk")
		ZipOutputStream(apk.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.closeEntry()
		}
		val command = listOf("env", "AAPT2=${aapt2.path}", "bash", script.path, apk.path)
		return runBounded(command, timeoutSeconds = 60).also { println("${apk.name}: exit ${it.exitCode}\n${it.output}") }
	}

	@Test
	fun `a manifest that queries Code on the Go's package fails the check, another package does not`(
		@TempDir dir: File,
	) {
		val cogo = checkQueries(dir, "org.appdevforall.codeonthego")
		assertWithMessage(cogo.output).that(cogo.exitCode).isEqualTo(1)
		assertThat(cogo.output).contains("FAIL: manifest <queries> lists package org.appdevforall.codeonthego")

		// the package id before the ADFA-174 rename is not Code on the Go's any more
		val other = checkQueries(dir, "com.itsaky.androidide")
		assertWithMessage(other.output).that(other.exitCode).isEqualTo(0)
		assertThat(other.output).contains("OK: no SQLite debugger found")
	}

	@Test
	fun `an APK the script cannot read exits 2 instead of passing as clean`(
		@TempDir dir: File,
	) {
		val aapt2 =
			File(dir, "aapt2").apply {
				writeText("#!/usr/bin/env bash\necho 'E: manifest (line=2)'\n")
				setExecutable(true)
			}

		fun check(apk: File) = runBounded(listOf("env", "AAPT2=${aapt2.path}", "bash", script.path, apk.path), timeoutSeconds = 60)

		val notZip = check(File(dir, "not-a-zip.apk").apply { writeText("not a zip") })
		assertWithMessage(notZip.output).that(notZip.exitCode).isEqualTo(2)
		assertThat(notZip.output).contains("cannot list the entries")

		// The entries list, but the deflated dex does not inflate: its first data bytes are overwritten
		val apk = File(dir, "bad-dex.apk")
		ZipOutputStream(apk.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("classes.dex"))
			zip.write(ByteArray(4096) { (it % 251).toByte() })
			zip.closeEntry()
		}
		val bytes = apk.readBytes()
		val data = 30 + "classes.dex".length + ((bytes[28].toInt() and 0xff) or ((bytes[29].toInt() and 0xff) shl 8))
		for (i in data until data + 8) bytes[i] = 0xff.toByte()
		apk.writeBytes(bytes)
		val badDex = check(apk)
		assertWithMessage(badDex.output).that(badDex.exitCode).isEqualTo(2)
		assertThat(badDex.output).contains("cannot read the dex files")
	}
}
