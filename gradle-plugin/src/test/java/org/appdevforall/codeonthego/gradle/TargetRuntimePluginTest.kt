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
		const val IDE_CERT_META = "org.appdevforall.codeonthego.targetruntime.IDE_CERT"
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
	fun `release variant does not get the runtime`(
		@TempDir dir: File,
	) {
		val project = writeApp(dir, applicationId = "com.example.app")

		buildWithRuntime(dir, project, ":app:processReleaseMainManifest")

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
	): String =
		buildProject(
			task = task,
			projectDir = project.toPath(),
			configureArgs = {
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_ENABLED}=true"
				it += "-P${GradlePluginConfig.PROPERTY_TARGET_RUNTIME_AAR}=${writeRuntimeAar(dir).absolutePath}"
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

	/** A stand-in AAR with the runtime's manifest (keep it in step with target-runtime's), so the test needs no build of the real module. */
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
					<provider android:name="$PROVIDER" android:authorities="${'$'}{applicationId}.cotg-target-runtime" android:exported="true">
						<meta-data android:name="$IDE_CERT_META" android:value="sha256:${'$'}{cotgIdeCert}" />
					</provider>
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
