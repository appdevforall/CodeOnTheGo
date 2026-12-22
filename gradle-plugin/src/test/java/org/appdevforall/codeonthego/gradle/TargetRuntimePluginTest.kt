package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ADFA-7720: the target runtime AAR reaches a user app's debug variant with its manifest entries,
 * and never CoGo's own build.
 */
class TargetRuntimePluginTest {
	private companion object {
		const val RUNTIME_NAMESPACE = "${BuildInfo.PACKAGE_NAME}.targetruntime"
		const val PROVIDER = "org.appdevforall.codeonthego.targetruntime.TargetRuntimeInstaller"
		const val SERVICE = "org.appdevforall.codeonthego.targetruntime.TargetControlService"
	}

	@Test
	fun `debug variant merges the runtime's queries, provider and service`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest")

		val manifest = mergedManifest(project, "debug")
		assertThat(manifest).contains("<package android:name=\"${BuildInfo.PACKAGE_NAME}\"")
		assertThat(manifest).contains(PROVIDER)
		assertThat(manifest).contains(SERVICE)
	}

	@Test
	fun `release variant does not get the runtime while debug does`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", ":app:processReleaseMainManifest")

		// Debug in the same build proves the runtime was configured, so the release check
		// cannot pass merely because the plugin did nothing.
		assertThat(mergedManifest(project, "debug")).contains(PROVIDER)
		assertThat(mergedManifest(project, "release")).doesNotContain(PROVIDER)
	}

	@Test
	fun `runtime is not added to CoGo's own build`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = BuildInfo.PACKAGE_NAME)

		val output = buildWithRuntime(dir, project, ":app:processDebugMainManifest")

		assertThat(output).contains("Skipping target runtime AAR for variant 'debug' of project ':app'")
		assertThat(mergedManifest(project, "debug")).doesNotContain(PROVIDER)
	}

	private fun buildWithRuntime(
		dir: File,
		project: File,
		task: String,
		vararg moreTasks: String,
	): String =
		buildProject(
			task = task,
			projectDir = project.toPath(),
			configureArgs = {
				it += moreTasks
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED}=true"
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR}=${writeRuntimeAar(dir).absolutePath}"
			},
		).output

	private fun writeApp(
		dir: File,
		applicationId: String,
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
			rootProject.name = "target-runtime"
			include(":app")
			""".trimIndent(),
		)
		File(project, "build.gradle.kts").writeText(
			"""
			plugins {
				id("com.android.application") version "${BuildInfo.AGP_VERSION_LATEST}" apply false
			}
			""".trimIndent(),
		)
		val app = File(project, "app")
		File(app, "src/main").mkdirs()
		File(app, "src/main/AndroidManifest.xml").writeText("<manifest />\n")
		File(app, "build.gradle.kts").writeText(
			"""
			plugins { id("com.android.application") }
			android {
				namespace = "com.example.app"
				compileSdk = 36
				defaultConfig {
					applicationId = "$applicationId"
					minSdk = 21
				}
			}
			""".trimIndent(),
		)
		return project
	}

	/** A stand-in AAR with the runtime's manifest, so the test needs no build of the real module. */
	private fun writeRuntimeAar(dir: File): File {
		val aar = File(dir, "target-runtime.aar")
		if (aar.isFile) {
			return aar
		}
		val manifest =
			"""
			<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$RUNTIME_NAMESPACE">
				<queries><package android:name="${BuildInfo.PACKAGE_NAME}" /></queries>
				<application>
					<provider android:name="$PROVIDER" android:authorities="${'$'}{applicationId}.cotg-target-runtime" android:exported="false" />
					<service android:name="$SERVICE" android:exported="true" />
				</application>
			</manifest>
			""".trimIndent()
		ZipOutputStream(aar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.write(manifest.toByteArray())
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("classes.jar"))
			zip.write(emptyJar())
			zip.closeEntry()
		}
		return aar
	}

	private fun mergedManifest(
		project: File,
		variant: String,
	): String =
		File(project, "app/build/intermediates/merged_manifest/$variant")
			.walk()
			.single { it.name == "AndroidManifest.xml" }
			.readText()

	private fun emptyJar(): ByteArray {
		val bytes = ByteArrayOutputStream()
		ZipOutputStream(bytes).use { it.putNextEntry(ZipEntry("META-INF/")) }
		return bytes.toByteArray()
	}
}
