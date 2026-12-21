package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * ADFA-7162: a Debug build carries CoGo's wrap.sh in the ABIs the phone will install, with legacy
 * JNI packaging, and keeps a wrap.sh of the project's own running behind it.
 */
class WrapShPluginTest {
	private companion object {
		const val V7 = "armeabi-v7a"
		const val V8 = "arm64-v8a"
		const val USER_SCRIPT = "#!/system/bin/sh\n# the project's own\nexec \"\$@\"\n"

		/** AGP_VERSION_MININUM's TestKit fixture does not configure at all yet (ADFA-5459). */
		const val MIN_AGP_DISABLED = "AGP 7.3.0 on Gradle 7.5.1 fails to configure any fixture (ADFA-5459)"
	}

	private val ours = WrapShPlugin.template()

	@Test
	fun `a v7-only app gets wrap sh in v7 only`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V7))

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V7)
	}

	@Test
	fun `a v8-only app gets wrap sh in v8 only`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8))

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V8)
	}

	@Test
	fun `an app with v7 and v8 libraries gets wrap sh in both`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V7, V8))

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V7, V8)
	}

	@Test
	fun `an app without native libraries gets wrap sh in every ABI`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		build(project)

		assertThat(wrapShAbis(project)).containsExactlyElementsIn(WrapShPlugin.ALL_ABIS)
		assertThat(apk(project).getValue("lib/$V8/wrap.sh").bytes.decodeToString()).isEqualTo(ours)
	}

	@Test
	fun `an AAR's v7 and v8 libraries under a v7 ABI filter give v7 only`(
		@TempDir dir: File,
	) {
		val project =
			writeApp(
				dir,
				defaultConfig = "ndk { abiFilters += \"$V7\" }",
				dependencies = "implementation(files(\"libs/native.aar\"))",
			)
		writeNativeAar(File(project, "app/libs/native.aar"), listOf(V7, V8))

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V7)
	}

	@Test
	fun `native libraries are deflated and the manifest leaves extraction on`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8))

		build(project)

		assertThat(apk(project).getValue("lib/$V8/libnative.so").method).isEqualTo(ZipEntry.DEFLATED)
		assertThat(packagedManifest(project)).doesNotContain("extractNativeLibs=\"false\"")
	}

	@Test
	fun `extractNativeLibs false fails with the message`(
		@TempDir dir: File,
	) {
		assertExtractNativeLibsFails(dir, BuildInfo.AGP_VERSION_LATEST, BuildInfo.AGP_VERSION_GRADLE_LATEST)
	}

	@Disabled(MIN_AGP_DISABLED)
	@Test
	fun `extractNativeLibs false fails with the message on the minimum AGP`(
		@TempDir dir: File,
	) {
		assertExtractNativeLibsFails(dir, BuildInfo.AGP_VERSION_MININUM, "7.5.1")
	}

	@Test
	fun `ABI splits fail with a message naming the experiment`(
		@TempDir dir: File,
	) {
		val project =
			writeApp(
				dir,
				nativeAbis = listOf(V7, V8),
				android = "splits { abi { isEnable = true; reset(); include(\"$V7\", \"$V8\") } }",
			)

		val failure = assertThrows<UnexpectedBuildFailure> { build(project) }

		assertThat(failure.buildResult.output).contains(WrapShPlugin.ABI_SPLITS_MESSAGE)
	}

	@Test
	fun `ABI splits in a module that is not built do not fail the build`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8))
		addSplitApp(project)

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V8)
		val failure = assertThrows<UnexpectedBuildFailure> { build(project, task = ":split:assembleDebug") }
		assertThat(failure.buildResult.output).contains(WrapShPlugin.ABI_SPLITS_MESSAGE)
	}

	@Test
	fun `the project's own wrap sh runs behind ours`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8))
		File(project, "app/src/main/resources/lib/$V8/wrap.sh").apply { parentFile.mkdirs() }.writeText(USER_SCRIPT)

		build(project)

		val entries = apk(project)
		assertThat(entries.getValue("lib/$V8/libcotg_user_wrap.so").bytes.decodeToString()).isEqualTo(USER_SCRIPT)
		assertThat(entries.getValue("lib/$V8/wrap.sh").bytes.decodeToString()).isEqualTo(ours)
		assertThat(apkNames(project).count { it == "lib/$V8/wrap.sh" }).isEqualTo(1)
		// The renamed script adds no ABI the app did not already have.
		assertThat(wrapShAbis(project)).containsExactly(V8)
	}

	@Test
	fun `a wrap sh in jniLibs is not packaged`(
		@TempDir dir: File,
	) {
		assertJniLibsWrapShDropped(dir, BuildInfo.AGP_VERSION_LATEST, BuildInfo.AGP_VERSION_GRADLE_LATEST)
	}

	@Disabled(MIN_AGP_DISABLED)
	@Test
	fun `a wrap sh in jniLibs is not packaged on the minimum AGP`(
		@TempDir dir: File,
	) {
		assertJniLibsWrapShDropped(dir, BuildInfo.AGP_VERSION_MININUM, "7.5.1")
	}

	@Test
	fun `a minified debuggable variant keeps wrap sh`(
		@TempDir dir: File,
	) {
		val project =
			writeApp(
				dir,
				nativeAbis = listOf(V8),
				android = "buildTypes { getByName(\"debug\") { isMinifyEnabled = true } }",
			)

		build(project)

		assertThat(wrapShAbis(project)).containsExactly(V8)
	}

	@ParameterizedTest(name = "configuration cache {0}")
	@ValueSource(booleans = [false, true])
	fun `Run after Debug drops wrap sh and legacy packaging, Debug after Run restores them`(
		configurationCache: Boolean,
		@TempDir dir: File,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8))
		val cache = if (configurationCache) "--configuration-cache" else "--no-configuration-cache"

		build(project, cache)
		assertThat(wrapShAbis(project)).containsExactly(V8)
		assertThat(apk(project).getValue("lib/$V8/libnative.so").method).isEqualTo(ZipEntry.DEFLATED)

		build(project, cache, wrapSh = false)
		assertThat(wrapShAbis(project)).isEmpty()
		assertThat(apk(project).getValue("lib/$V8/libnative.so").method).isEqualTo(ZipEntry.STORED)

		build(project, cache)
		assertThat(wrapShAbis(project)).containsExactly(V8)
		assertThat(apk(project).getValue("lib/$V8/libnative.so").method).isEqualTo(ZipEntry.DEFLATED)
	}

	@Test
	fun `wrap sh is not added to CoGo's own build`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = BuildInfo.PACKAGE_NAME, nativeAbis = listOf(V8))

		val output = build(project)

		assertThat(output).contains("Skipping wrap.sh for project ':app': this is CoGo itself")
		assertThat(wrapShAbis(project)).isEmpty()
	}

	private fun assertExtractNativeLibsFails(
		dir: File,
		agpVersion: String,
		gradleVersion: String,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8), agpVersion = agpVersion)
		File(project, "app/src/main/AndroidManifest.xml").writeText(
			"""
			<manifest xmlns:android="http://schemas.android.com/apk/res/android">
				<application android:extractNativeLibs="false" />
			</manifest>
			""".trimIndent(),
		)

		val failure = assertThrows<UnexpectedBuildFailure> { build(project, gradleVersion = gradleVersion) }

		assertThat(failure.buildResult.output).contains(WrapShPlugin.EXTRACT_NATIVE_LIBS_MESSAGE)
	}

	private fun assertJniLibsWrapShDropped(
		dir: File,
		agpVersion: String,
		gradleVersion: String,
	) {
		val project = writeApp(dir, nativeAbis = listOf(V8), agpVersion = agpVersion)
		File(project, "app/src/main/jniLibs/$V8/wrap.sh").writeText(USER_SCRIPT)

		build(project, gradleVersion = gradleVersion)

		assertThat(apkNames(project).count { it == "lib/$V8/wrap.sh" }).isEqualTo(1)
		assertThat(apk(project).getValue("lib/$V8/wrap.sh").bytes.decodeToString()).isEqualTo(ours)
		assertThat(apkNames(project)).doesNotContain("lib/$V8/libcotg_user_wrap.so")
	}

	private fun build(
		project: File,
		vararg extraArgs: String,
		wrapSh: Boolean = true,
		gradleVersion: String = BuildInfo.AGP_VERSION_GRADLE_LATEST,
		task: String = ":app:assembleDebug",
	): String =
		// wrap.sh brings the runtime, which needs its AAR.
		buildProject(
			task = task,
			gradleVersion = gradleVersion,
			projectDir = project.toPath(),
			configureArgs = {
				if (wrapSh) {
					it += "-P${GradlePluginConfig.PROPERTY_WRAPSH_ENABLED}=true"
					val aar = TargetRuntimeFixture.writeRuntimeAar(project.parentFile)
					it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR}=${aar.absolutePath}"
				}
				it += extraArgs
			},
		).output

	private fun writeApp(
		dir: File,
		applicationId: String = "com.example.app",
		nativeAbis: List<String> = emptyList(),
		defaultConfig: String = "",
		android: String = "",
		dependencies: String = "",
		agpVersion: String = BuildInfo.AGP_VERSION_LATEST,
	): File {
		val project = File(dir, "project").apply { mkdirs() }
		File(project, "settings.gradle.kts").writeText(
			"""
			pluginManagement {
				repositories {
					google()
					mavenCentral()
					gradlePluginPortal()
				}
			}
			dependencyResolutionManagement {
				repositories {
					google()
					mavenCentral()
				}
			}
			rootProject.name = "wrap-sh"
			include(":app")
			""".trimIndent(),
		)
		File(project, "build.gradle.kts").writeText(
			"""
			plugins {
				id("com.android.application") version "$agpVersion" apply false
			}
			""".trimIndent(),
		)
		val app = File(project, "app")
		File(app, "src/main").mkdirs()
		File(app, "src/main/AndroidManifest.xml").writeText("<manifest />\n")
		for (abi in nativeAbis) {
			File(app, "src/main/jniLibs/$abi/libnative.so").apply { parentFile.mkdirs() }.writeBytes(ByteArray(4096))
		}
		File(app, "build.gradle.kts").writeText(
			"""
			plugins { id("com.android.application") }
			android {
				namespace = "com.example.app"
				compileSdk = 36
				defaultConfig {
					applicationId = "$applicationId"
					minSdk = 23
					$defaultConfig
				}
				$android
			}
			dependencies { $dependencies }
			""".trimIndent(),
		)
		return project
	}

	/** A second app module, `:split`, with ABI splits on. */
	private fun addSplitApp(project: File) {
		val settings = File(project, "settings.gradle.kts")
		settings.writeText(settings.readText() + "\ninclude(\":split\")\n")
		val module = File(project, "split")
		File(module, "src/main").mkdirs()
		File(module, "src/main/AndroidManifest.xml").writeText("<manifest />\n")
		File(module, "build.gradle.kts").writeText(
			"""
			plugins { id("com.android.application") }
			android {
				namespace = "com.example.split"
				compileSdk = 36
				defaultConfig {
					applicationId = "com.example.split"
					minSdk = 23
				}
				splits { abi { isEnable = true; reset(); include("$V7", "$V8") } }
			}
			""".trimIndent(),
		)
	}

	private fun writeNativeAar(
		aar: File,
		abis: List<String>,
	) {
		aar.parentFile.mkdirs()
		ZipOutputStream(aar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.write("<manifest package=\"com.example.nativeaar\" />\n".toByteArray())
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("classes.jar"))
			zip.write(emptyJar())
			zip.closeEntry()
			for (abi in abis) {
				zip.putNextEntry(ZipEntry("jni/$abi/libaar.so"))
				zip.write(ByteArray(4096))
				zip.closeEntry()
			}
		}
	}

	private class Entry(
		val method: Int,
		val bytes: ByteArray,
	)

	private fun apkFile(project: File): File =
		File(project, "app/build/outputs/apk/debug")
			.walk()
			.single { it.name.endsWith(".apk") }

	private fun apk(project: File): Map<String, Entry> =
		ZipFile(apkFile(project)).use { zip ->
			zip.entries().asSequence().associate { entry ->
				entry.name to Entry(entry.method, zip.getInputStream(entry).use { it.readBytes() })
			}
		}

	private fun apkNames(project: File): List<String> =
		ZipFile(apkFile(project)).use { zip ->
			zip
				.entries()
				.asSequence()
				.map { it.name }
				.toList()
		}

	private fun wrapShAbis(project: File): List<String> =
		apkNames(project)
			.filter { it.startsWith("lib/") && it.endsWith("/wrap.sh") }
			.map { it.removePrefix("lib/").removeSuffix("/wrap.sh") }

	private fun packagedManifest(project: File): String =
		File(project, "app/build/intermediates")
			.walk()
			.filter { it.name == "AndroidManifest.xml" && it.path.contains("packaged_manifests") }
			.single()
			.readText()

	private fun emptyJar(): ByteArray {
		val bytes = ByteArrayOutputStream()
		ZipOutputStream(bytes).use { it.putNextEntry(ZipEntry("META-INF/")) }
		return bytes.toByteArray()
	}
}
