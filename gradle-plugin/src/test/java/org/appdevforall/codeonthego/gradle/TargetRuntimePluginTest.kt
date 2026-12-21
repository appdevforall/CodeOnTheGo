package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * ADFA-7720: the target runtime AAR reaches a user app's debug variant with its manifest entries,
 * and never CoGo's own build.
 */
class TargetRuntimePluginTest {
	private companion object {
		const val PROVIDER = TargetRuntimeFixture.PROVIDER
		const val SERVICE = TargetRuntimeFixture.SERVICE
		const val IDE_CERT_META = TargetRuntimeFixture.IDE_CERT_META
		const val CERT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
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
	fun `debug variant bakes CoGo's certificate into the provider`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", ideCert = CERT.uppercase())

		assertThat(mergedManifest(project, "debug")).contains("android:value=\"sha256:$CERT\"")
	}

	@Test
	fun `without a certificate the merge still succeeds and bakes an empty value`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", ideCert = null)

		val manifest = mergedManifest(project, "debug")
		assertThat(manifest).contains(IDE_CERT_META)
		assertThat(manifest).contains("android:value=\"sha256:\"")
	}

	@Test
	fun `a build that adds wrap_sh carries the runtime without its own flag`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", runtimeFlag = false, wrapSh = true)

		assertThat(mergedManifest(project, "debug")).contains(PROVIDER)
	}

	@Test
	fun `a build with neither flag has no runtime`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", runtimeFlag = false)

		assertThat(mergedManifest(project, "debug")).doesNotContain(PROVIDER)
	}

	@Test
	fun `release variant does not get the runtime while debug does`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processDebugMainManifest", moreTasks = listOf(":app:processReleaseMainManifest"))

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
		ideCert: String? = CERT,
		runtimeFlag: Boolean = true,
		wrapSh: Boolean = false,
		moreTasks: List<String> = emptyList(),
	): String =
		buildProject(
			task = task,
			projectDir = project.toPath(),
			configureArgs = {
				it += moreTasks
				if (runtimeFlag) it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED}=true"
				if (wrapSh) it += "-P${GradlePluginConfig.PROPERTY_WRAPSH_ENABLED}=true"
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR}=${TargetRuntimeFixture.writeRuntimeAar(dir).absolutePath}"
				if (ideCert != null) {
					it += "-P${GradlePluginConfig.PROPERTY_IDE_CERT}=$ideCert"
				}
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

	private fun mergedManifest(
		project: File,
		variant: String,
	): String =
		File(project, "app/build/intermediates/merged_manifest/$variant")
			.walk()
			.single { it.name == "AndroidManifest.xml" }
			.readText()
}
