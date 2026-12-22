package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_LOG_SENDER_AAR
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_LOG_SENDER_ENABLED
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ADFA-7704: a library component whose class reaches the app only on the runtime classpath
 * (LeakCanary's PlumberInstaller, via plumber-android, in CoGo's own build). The proxy generator
 * and the proxy compile must both search the runtime classpath, on every AGP Quick Build supports.
 */
class QuickBuildRuntimeOnlyComponentTest {
	companion object {
		private const val LOG_SENDER_PROVIDER_CLASS = "com.example.logsender.LogSenderInstaller"

		@JvmStatic
		fun toolchains(): List<AgpToolchain> = listOf(AgpToolchain.LATEST, AgpToolchain.AGP_8_7)
	}

	@ParameterizedTest
	@MethodSource("toolchains")
	fun `a provider whose class is runtime-only compiles into a proxy`(
		toolchain: AgpToolchain,
		@TempDir dir: File,
	) {
		val project = writeRuntimeOnlyComponentProject(dir, toolchain)

		buildQuickBuildPayload(project, toolchain)

		val proxies =
			File(project, "app/build/quickbuild/debug/proxy-classes")
				.walk()
				.filter { it.extension == "class" }
				.map { it.name }
				.toList()
		assertThat(proxies).contains("Proxy0Provider.class")
	}

	/**
	 * A recorded service makes every code-bearing deploy restart the process, so a dependency's
	 * own service must be recognized as library-owned even when only the runtime classpath has it.
	 */
	@ParameterizedTest
	@MethodSource("toolchains")
	fun `a runtime-only library service is treated as library-owned and not recorded`(
		toolchain: AgpToolchain,
		@TempDir dir: File,
	) {
		val project = writeRuntimeOnlyComponentProject(dir, toolchain)

		buildQuickBuildPayload(project, toolchain)

		val manifestInfo = File(project, "app/build/quickbuild/debug/manifest-info.json").readText()
		assertThat(manifestInfo).doesNotContain(RUNTIME_ONLY_SERVICE_CLASS)
		assertThat(manifestInfo).contains(RUNTIME_ONLY_PROVIDER_CLASS)
	}

	/**
	 * CoGo injects the LogSender AAR as a file dependency on the runtime classpath only, so its
	 * provider is the original runtime-only component; the proxy compile must find it without
	 * being told about the AAR by name.
	 */
	@ParameterizedTest
	@MethodSource("toolchains")
	fun `a provider from the injected LogSender AAR compiles into a proxy`(
		toolchain: AgpToolchain,
		@TempDir dir: File,
	) {
		val project = writeRuntimeOnlyComponentProject(dir, toolchain)
		val logSenderAar = writeLogSenderAar(dir)

		buildQuickBuildPayload(project, toolchain) {
			it.add("-P$PROPERTY_LOG_SENDER_ENABLED=true")
			it.add("-P$PROPERTY_LOG_SENDER_AAR=${logSenderAar.absolutePath}")
		}

		val manifestInfo = File(project, "app/build/quickbuild/debug/manifest-info.json").readText()
		assertThat(manifestInfo).contains(LOG_SENDER_PROVIDER_CLASS)
		val proxies =
			File(project, "app/build/quickbuild/debug/proxy-classes")
				.walk()
				.filter { it.extension == "class" }
				.map { it.name }
				.toList()
		assertThat(proxies).containsAtLeast("Proxy0Provider.class", "Proxy1Provider.class")
	}

	private fun writeLogSenderAar(dir: File): File {
		val aar = File(dir, "logsender.aar")
		ZipOutputStream(aar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
			zip.write(
				(
					"<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"" +
						" package=\"${LogSenderPlugin.LOG_SENDER_NAMESPACE}\"><application>" +
						"<provider android:name=\"$LOG_SENDER_PROVIDER_CLASS\"" +
						" android:authorities=\"com.example.logsender\" android:exported=\"false\" />" +
						"</application></manifest>\n"
				).toByteArray(),
			)
			zip.closeEntry()
			zip.putNextEntry(ZipEntry("classes.jar"))
			zip.write(jarWithEmptyClass(LOG_SENDER_PROVIDER_CLASS))
			zip.closeEntry()
		}
		return aar
	}
}
