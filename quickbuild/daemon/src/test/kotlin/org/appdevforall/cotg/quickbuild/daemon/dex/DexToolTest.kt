package org.appdevforall.cotg.quickbuild.daemon.dex

import com.google.common.truth.Truth.assertThat
import org.appdevforall.cotg.quickbuild.daemon.TestSdk
import org.appdevforall.cotg.quickbuild.daemon.compile.JavaCompileStep
import org.appdevforall.cotg.quickbuild.daemon.greeterLibJar
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The dex paths that need a host SDK are guarded per-test: build-tools' d8.jar carries the
 * same com.android.tools.r8.D8 the device-provisioned r8.jar does, so those exercise the
 * exact reflective path. The two failure paths below never reach d8 and so must run
 * everywhere - a class-level guard would skip them on an SDK-less host.
 */
class DexToolTest {
	@TempDir
	lateinit var tempDir: File

	private fun compileTinyClass(): File {
		val source =
			File(tempDir, "Tiny.java").apply {
				writeText("package demo;\n\npublic class Tiny {\n\tpublic int two() { return 2; }\n}\n")
			}
		val classesDir = File(tempDir, "classes").apply { mkdirs() }
		val result = JavaCompileStep.compile(listOf(source), emptyList(), classesDir)
		check(result.success) { "fixture compile failed: ${result.diagnostics}" }
		return classesDir
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `dexes compiled classes into a valid classes dex`() {
		val classesDir = compileTinyClass()
		val outDir = File(tempDir, "dex")

		DexTool(TestSdk.d8Jar()!!, TestSdk.androidJar()!!, minApi = 30, classpath = emptyList()).use { tool ->
			val result = tool.dex(listOf(classesDir), outDir)

			assertThat(result).isInstanceOf(DexTool.Result.Success::class.java)
			val dexFile = (result as DexTool.Result.Success).dexFile
			assertThat(dexFile.name).isEqualTo("classes.dex")
			assertThat(dexFile.length()).isGreaterThan(0)
			// The dex magic: "dex\n" then the version.
			val magic = dexFile.readBytes().take(4).toByteArray()
			assertThat(magic).isEqualTo(byteArrayOf(0x64, 0x65, 0x78, 0x0a))
		}
	}

	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `reports how many classes and bytes the pass moved`() {
		// The strip pass rewrites the WHOLE tree every build, so these counts - not the
		// edit's size - are what its cost scales with, and they are what makes a slow
		// stripMillis readable.
		val classesDir = compileTinyClass()
		val classFile = File(classesDir, "demo/Tiny.class")

		DexTool(TestSdk.d8Jar()!!, TestSdk.androidJar()!!, minApi = 30, classpath = emptyList()).use { tool ->
			val result = tool.dex(listOf(classesDir), File(tempDir, "dex")) as DexTool.Result.Success

			assertThat(result.stats.classFiles).isEqualTo(1)
			assertThat(result.stats.classBytes).isEqualTo(classFile.length())
		}
	}

	/**
	 * Compiles `demo.Hello`, which implements [greeterLibJar]'s `lib.Greeter` without overriding its
	 * default method.
	 *
	 * @return the lib jar and the classes dir holding `demo/Hello.class`.
	 */
	private fun greeterUser(): Pair<File, File> {
		val libJar = greeterLibJar(tempDir)
		val userSource =
			File(tempDir, "Hello.java").apply {
				writeText("package demo;\n\npublic class Hello implements lib.Greeter {}\n")
			}
		val userClasses = File(tempDir, "classes").apply { mkdirs() }
		val compiled = JavaCompileStep.compile(listOf(userSource), listOf(libJar), userClasses)
		check(compiled.success) { "fixture compile failed: ${compiled.diagnostics}" }
		return libJar to userClasses
	}

	/**
	 * ADFA-5425. Below API 24 AGP desugars a library interface's default method into an abstract
	 * method plus a static one on `Greeter$-CC`, and every class implementing the interface must
	 * carry a forwarding method to it. d8 can only write that forwarding method when it sees the
	 * interface on the classpath; without it the app dies with AbstractMethodError on every save.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `a class implementing a library default method forwards to the desugared companion below API 24`() {
		val (libJar, userClasses) = greeterUser()

		DexTool(TestSdk.d8Jar()!!, TestSdk.androidJar()!!, minApi = 21, classpath = listOf(libJar)).use { tool ->
			val result = tool.dex(listOf(userClasses), File(tempDir, "dex")) as DexTool.Result.Success

			assertThat(String(result.dexFile.readBytes(), Charsets.ISO_8859_1)).contains("Llib/Greeter\$-CC;")
		}
	}

	/**
	 * d8 only warns when the interface is missing from its classpath, skips the forwarding method and
	 * still succeeds, so the warning is the only sign before the device's AbstractMethodError.
	 */
	@Test
	@EnabledIf("org.appdevforall.cotg.quickbuild.daemon.TestSdk#dexToolchainAvailable")
	fun `a desugaring warning about a type missing from the classpath reaches the log`() {
		val (_, userClasses) = greeterUser()
		val logged = mutableListOf<String>()

		DexTool(TestSdk.d8Jar()!!, TestSdk.androidJar()!!, minApi = 21, classpath = emptyList(), warn = { logged += it }).use { tool ->
			assertThat(tool.dex(listOf(userClasses), File(tempDir, "dex"))).isInstanceOf(DexTool.Result.Success::class.java)
		}

		assertThat(logged).hasSize(1)
		assertThat(logged.single()).contains("lib.Greeter")
	}

	@Test
	fun `empty classes dirs fail with a message, not a throw`() {
		val emptyDir = File(tempDir, "empty").apply { mkdirs() }

		// No SDK anywhere in this test on purpose: the no-input check must answer before
		// d8 is ever loaded, so the tool paths are never opened.
		DexTool(File(tempDir, "unopened-d8.jar"), File(tempDir, "unopened-android.jar"), minApi = 30, classpath = emptyList()).use { tool ->
			val result = tool.dex(listOf(emptyDir), File(tempDir, "dex"))

			assertThat(result).isInstanceOf(DexTool.Result.Failed::class.java)
			assertThat((result as DexTool.Result.Failed).message).contains("no .class files")
		}
	}

	@Test
	fun `an unusable d8 jar fails with a message, not a throw`() {
		val bogusJar = File(tempDir, "bogus.jar").apply { writeText("not a jar") }
		val classesDir = compileTinyClass()

		// The r8 class lookup fails on the bogus jar before the platform jar is read, so
		// this covers the wrong-build-tools-layout path on any host, SDK or not.
		DexTool(bogusJar, File(tempDir, "unopened-android.jar"), minApi = 30, classpath = emptyList()).use { tool ->
			val result = tool.dex(listOf(classesDir), File(tempDir, "dex"))

			assertThat(result).isInstanceOf(DexTool.Result.Failed::class.java)
		}
	}
}
