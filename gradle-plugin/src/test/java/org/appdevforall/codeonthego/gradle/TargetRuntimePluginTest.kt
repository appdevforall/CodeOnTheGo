package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * ADFA-7162: the target runtime reaches a user app's debuggable variants, with INTERNET, and never
 * its release build or CoGo's own.
 */
class TargetRuntimePluginTest {
	private companion object {
		const val PROVIDER = TargetRuntimeFixture.PROVIDER
		const val IDE_CERT_META = TargetRuntimeFixture.IDE_CERT_META
		const val INTERNET = "android.permission.INTERNET"
		const val CERT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	}

	@Test
	fun `debug variant merges the provider, first in init order, and INTERNET`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		buildWithRuntime(dir, project, listOf("debug"))

		val manifest = mergedManifest(project, "debug")
		assertThat(manifest).contains(PROVIDER)
		assertThat(manifest).contains("android:authorities=\"com.example.app.cotg-target-runtime\"")
		assertThat(manifest).contains("android:initOrder=\"2147483647\"")
		assertThat(manifest).contains(INTERNET)
	}

	@Test
	fun `a debuggable variant of any name gets the runtime and release does not`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		buildWithRuntime(dir, project, listOf("staging", "release"))

		assertThat(mergedManifest(project, "staging")).contains(PROVIDER)
		assertThat(mergedManifest(project, "staging")).contains(INTERNET)
		assertThat(mergedManifest(project, "release")).doesNotContain(PROVIDER)
		assertThat(mergedManifest(project, "release")).doesNotContain(INTERNET)
	}

	@Test
	fun `a build without the property has no runtime and no INTERNET`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		buildWithRuntime(dir, project, listOf("debug"), runtimeFlag = false)

		assertThat(mergedManifest(project, "debug")).doesNotContain(PROVIDER)
		assertThat(mergedManifest(project, "debug")).doesNotContain(INTERNET)
	}

	@Test
	fun `debug variant bakes CoGo's certificate into the provider`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		buildWithRuntime(dir, project, listOf("debug"), ideCert = CERT.uppercase())

		assertThat(mergedManifest(project, "debug")).contains("android:value=\"sha256:$CERT\"")
	}

	@Test
	fun `without a certificate the merge still succeeds and bakes an empty value`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir)

		buildWithRuntime(dir, project, listOf("debug"), ideCert = null)

		val manifest = mergedManifest(project, "debug")
		assertThat(manifest).contains(IDE_CERT_META)
		assertThat(manifest).contains("android:value=\"sha256:\"")
	}

	@Test
	fun `runtime is not added to CoGo's own build`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = BuildInfo.PACKAGE_NAME)

		val output = buildWithRuntime(dir, project, listOf("debug"))

		assertThat(output).contains("Skipping target runtime AAR for variant 'debug' of project ':app'")
		assertThat(mergedManifest(project, "debug")).doesNotContain(PROVIDER)
	}

	private fun buildWithRuntime(
		dir: File,
		project: File,
		variants: List<String>,
		ideCert: String? = CERT,
		runtimeFlag: Boolean = true,
	): String {
		// The packaged manifest is the one that includes every transform of the merged manifest.
		val tasks = variants.map { ":app:process${it.replaceFirstChar(Char::uppercase)}ManifestForPackage" }
		return buildProject(
			task = tasks.first(),
			projectDir = project.toPath(),
			configureArgs = {
				it += tasks.drop(1)
				if (runtimeFlag) it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED}=true"
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR}=${TargetRuntimeFixture.writeRuntimeAar(dir).absolutePath}"
				if (ideCert != null) {
					it += "-P${GradlePluginConfig.PROPERTY_IDE_CERT}=$ideCert"
				}
			},
		).output
	}

	private fun writeApp(
		dir: File,
		applicationId: String = "com.example.app",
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
				buildTypes {
					create("staging") { isDebuggable = true }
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
		File(project, "app/build/intermediates/packaged_manifests/$variant")
			.walk()
			.single { it.name == "AndroidManifest.xml" }
			.readText()
}
