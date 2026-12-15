package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LogSenderPluginTest {
	private companion object {
		const val AAR_MARKER_PERMISSION = "com.example.permission.FROM_LOGSENDER_AAR"

		// The newest pair before Gradle 8.11, which added ProjectDependency.getPath().
		const val PRE_PROJECT_PATH_AGP = "8.7.3"
		const val PRE_PROJECT_PATH_GRADLE = "8.10.2"
	}

	/**
	 * ADFA-7661: when CoGo builds itself, :app already depends on :logsender, and the injected
	 * logsender.aar is a second library with the same namespace. AGP 9 fails the manifest merge
	 * on that, so the plugin must not inject the AAR.
	 */
	@Test
	fun `aar is not injected when the app already depends on the logsender project`(
		@TempDir dir: File,
	) {
		val project = writeAppDependingOnLibrary(dir, libraryNamespace = LogSenderPlugin.LOG_SENDER_NAMESPACE)

		val result =
			buildProject(
				logSenderAar = writeLogSenderAar(dir),
				task = ":app:processDebugMainManifest",
				projectDir = project.toPath(),
			)

		assertThat(result.output).contains("Skipping LogSender AAR for variant 'debug' of project ':app'")
		assertThat(mergedManifest(project)).doesNotContain(AAR_MARKER_PERMISSION)
	}

	/** On-device builds on high-memory devices run with the configuration cache. */
	@Test
	fun `aar is not injected when the app already depends on the logsender project under the configuration cache`(
		@TempDir dir: File,
	) {
		val project = writeAppDependingOnLibrary(dir, libraryNamespace = LogSenderPlugin.LOG_SENDER_NAMESPACE)

		val result =
			buildProject(
				logSenderAar = writeLogSenderAar(dir),
				task = ":app:processDebugMainManifest",
				projectDir = project.toPath(),
				configureArgs = { it += "--configuration-cache" },
			)

		assertThat(result.output).contains("Skipping LogSender AAR for variant 'debug' of project ':app'")
	}

	@Test
	fun `aar is injected when no dependency has the logsender namespace`(
		@TempDir dir: File,
	) {
		val project = writeAppDependingOnLibrary(dir, libraryNamespace = "com.example.lib")

		val result =
			buildProject(
				logSenderAar = writeLogSenderAar(dir),
				task = ":app:processDebugMainManifest",
				projectDir = project.toPath(),
			)

		assertThat(result.output).doesNotContain("Skipping LogSender AAR")
		assertThat(mergedManifest(project)).contains(AAR_MARKER_PERMISSION)
	}

	/** User projects may run any Gradle that AGP_VERSION_MINIMUM supports, not only the latest. */
	@Test
	fun `aar is not injected when the app already depends on the logsender project on Gradle before 8_11`(
		@TempDir dir: File,
	) {
		val project =
			writeAppDependingOnLibrary(
				dir,
				libraryNamespace = LogSenderPlugin.LOG_SENDER_NAMESPACE,
				agpVersion = PRE_PROJECT_PATH_AGP,
			)

		val result =
			buildProject(
				gradleVersion = PRE_PROJECT_PATH_GRADLE,
				logSenderAar = writeLogSenderAar(dir),
				task = ":app:processDebugMainManifest",
				projectDir = project.toPath(),
			)

		assertThat(result.output).contains("Skipping LogSender AAR for variant 'debug' of project ':app'")
		assertThat(mergedManifest(project)).doesNotContain(AAR_MARKER_PERMISSION)
	}

	@Test
	fun `aar is injected when no dependency has the logsender namespace on Gradle before 8_11`(
		@TempDir dir: File,
	) {
		val project =
			writeAppDependingOnLibrary(dir, libraryNamespace = "com.example.lib", agpVersion = PRE_PROJECT_PATH_AGP)

		val result =
			buildProject(
				gradleVersion = PRE_PROJECT_PATH_GRADLE,
				logSenderAar = writeLogSenderAar(dir),
				task = ":app:processDebugMainManifest",
				projectDir = project.toPath(),
			)

		assertThat(result.output).doesNotContain("Skipping LogSender AAR")
		assertThat(mergedManifest(project)).contains(AAR_MARKER_PERMISSION)
	}

	private fun writeAppDependingOnLibrary(
		dir: File,
		libraryNamespace: String,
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
			rootProject.name = "logsender-dedup"
			include(":app", ":lib")
			""".trimIndent(),
		)
		File(project, "build.gradle.kts").writeText(
			"""
			plugins {
				id("com.android.application") version "$agpVersion" apply false
				id("com.android.library") version "$agpVersion" apply false
			}
			""".trimIndent(),
		)
		writeModule(
			File(project, "app"),
			plugin = "com.android.application",
			namespace = "com.example.app",
			dependencies = "implementation(project(\":lib\"))",
		)
		writeModule(File(project, "lib"), plugin = "com.android.library", namespace = libraryNamespace, dependencies = "")
		return project
	}

	private fun writeModule(
		module: File,
		plugin: String,
		namespace: String,
		dependencies: String,
	) {
		File(module, "src/main").mkdirs()
		File(module, "src/main/AndroidManifest.xml").writeText("<manifest />\n")
		File(module, "build.gradle.kts").writeText(
			"""
			plugins { id("$plugin") }
			android {
				namespace = "$namespace"
				compileSdk = 36
				defaultConfig { minSdk = 21 }
			}
			dependencies { $dependencies }
			""".trimIndent(),
		)
	}

	private fun writeLogSenderAar(dir: File): File {
		val aar = File(dir, "logsender.aar")
		ZipOutputStream(aar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.write(
				(
					"<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"" +
						" package=\"${LogSenderPlugin.LOG_SENDER_NAMESPACE}\">" +
						"<uses-permission android:name=\"$AAR_MARKER_PERMISSION\" /></manifest>\n"
				).toByteArray(),
			)
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("classes.jar"))
			zip.write(emptyJar())
			zip.closeEntry()
		}
		return aar
	}

	private fun mergedManifest(project: File): String =
		File(project, "app/build/intermediates/merged_manifest")
			.walk()
			.single { it.name == "AndroidManifest.xml" }
			.readText()

	private fun emptyJar(): ByteArray {
		val bytes = java.io.ByteArrayOutputStream()
		ZipOutputStream(bytes).use { it.putNextEntry(ZipEntry("META-INF/")) }
		return bytes.toByteArray()
	}
}
