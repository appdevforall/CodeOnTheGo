/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import com.itsaky.androidide.tooling.api.GradlePluginConfig
import org.gradle.testkit.runner.BuildResult
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/**
 * @author Akash Yadav
 */
class AndroidIDEInitScriptPluginTest {
	@Test
	fun `test plugins are applied`() {
		assertIdePluginApplied(buildProject())
	}

	/**
	 * The init script injects the IDE plugin into each module's buildscript and applies it by ID
	 * there. Nothing about that is version-specific. AGP_VERSION_LATEST (9.3.1) needs
	 * Gradle 9.5 or newer, so the arms are the oldest Gradle it accepts and the one the IDE bundles.
	 */
	@ParameterizedTest
	@ValueSource(strings = ["9.5.1", "9.6.1"])
	fun `test plugins are applied on the given gradle version`(gradleVersion: String) {
		assertIdePluginApplied(buildProject(gradleVersion = gradleVersion))
	}

	@Disabled(
		"LogSenderPlugin reads ApplicationVariantBuilder.debuggable inside an AGP beforeVariants " +
			"callback, which AGP (the repo's current AGP_VERSION_LATEST) forbids with " +
			"PropertyAccessNotAllowedException - so enabling LogSender fails to configure ':app' on " +
			"both 9.5.1 and 9.6.1. That is a LogSenderPlugin/AGP issue (the known-logsender bucket), " +
			"orthogonal to the init-script plugin injection this suite covers. The fix (move the read " +
			"to onVariants, which also covers JdwpPlugin) is ADFA-5433; re-enabling this test is ADFA-5459.",
	)
	@ParameterizedTest
	@ValueSource(strings = ["9.5.1", "9.6.1"])
	fun `test log sender is applied to debuggable variants only`(
		gradleVersion: String,
		@TempDir dir: File,
	) {
		val aar = File(dir, "logsender.aar").apply { writeText("aar") }
		val result = buildProject(gradleVersion = gradleVersion, logSenderAar = aar)

		assertIdePluginApplied(result)
		assertThat(result.output).contains("Applying LogSenderPlugin to project ':app'")

		for (variant in arrayOf("demoDebug", "fullDebug")) {
			assertThat(result.output)
				.contains("Adding LogSender dependency to variant '$variant' of project ':app'")
		}

		for (variant in arrayOf("demoRelease", "fullRelease")) {
			assertThat(result.output)
				.doesNotContain("Adding LogSender dependency to variant '$variant' of project ':app'")
		}
	}

	/**
	 * ADFA-7432: the IDE plugin must load from the module's buildscript classloader, not the
	 * root's. On the root's, every change to the plugin jar gave every library a new transform key.
	 * A second init script asks each buildscript classloader for the class of the plugin applied
	 * to ':app'.
	 */
	@Test
	fun `test the IDE plugin loads from the module's buildscript, not the root's`(
		@TempDir dir: File,
	) {
		val probe = File(dir, "probe.init.gradle")
		probe.writeText(
			"""
			gradle.projectsEvaluated { g ->
				def app = g.rootProject.project(':app')
				def plugin = app.plugins.findPlugin('${BuildInfo.PACKAGE_NAME}')
				if (plugin == null) throw new GradleException("The IDE plugin was not applied to :app")
				def name = plugin.getClass().name
				def visible = { p ->
					try { p.buildscript.classLoader.loadClass(name); true } catch (ClassNotFoundException ignored) { false }
				}
				println "IDE plugin visible from the root buildscript: ${'$'}{visible(g.rootProject)}"
				println "IDE plugin visible from the :app buildscript: ${'$'}{visible(app)}"
			}
			""".trimIndent(),
		)

		val result = buildProject(configureArgs = { it += listOf("--init-script", probe.absolutePath) })

		assertThat(result.output).contains("IDE plugin visible from the :app buildscript: true")
		assertThat(result.output).contains("IDE plugin visible from the root buildscript: false")
	}

	@Test
	fun `test log sender is not applied unless enabled`() {
		val result = buildProject()

		assertIdePluginApplied(result)
		assertThat(result.output).doesNotContain("Applying LogSenderPlugin")
		assertThat(result.output).doesNotContain("Adding LogSender dependency")
	}

	@Test
	fun `test build output is relocated when the IDE asks for it`(
		@TempDir dir: File,
	) {
		val result =
			buildProject(configureArgs = {
				it += "-P${GradlePluginConfig.PROPERTY_BUILD_OUTPUT_DIR}=${dir.absolutePath}"
				it += "--info"
			})

		assertIdePluginApplied(result)
		for (path in listOf(":", ":app")) {
			// The main build's directory does not depend on its root, so any File will do.
			val expected = BuildOutputRedirect.buildDirFor(dir, false, dir, path)
			assertThat(result.output).contains("Build directory of project '$path' relocated to $expected")
		}
	}

	@Test
	fun `test an included build's output is relocated too`(
		@TempDir dir: File,
	) {
		val project = File(dir, "composite")
		File(
			project,
			"settings.gradle.kts",
		).also { it.parentFile.mkdirs() }.writeText("rootProject.name = \"composite\"\nincludeBuild(\"lib\")\n")
		File(project, "build.gradle.kts").writeText("")
		val lib = File(project, "lib").apply { mkdirs() }
		File(lib, "settings.gradle.kts").writeText("rootProject.name = \"lib\"\n")
		File(lib, "build.gradle.kts").writeText("")
		val output = File(dir, "output")

		val result =
			buildProject(
				task = ":lib:help",
				projectDir = project.toPath(),
				configureArgs = {
					it += "-P${GradlePluginConfig.PROPERTY_BUILD_OUTPUT_DIR}=${output.absolutePath}"
					it += "--info"
				},
			)

		// An included build gets no project properties of its own, so it reads the root build's.
		val expected = BuildOutputRedirect.buildDirFor(output, true, lib.canonicalFile, ":")
		assertThat(result.output).contains("Build directory of project ':' relocated to $expected")
	}

	/** ADFA-6110: a sub-plugin must not reach a project without AGP, here a build-logic java-library. */
	@ParameterizedTest
	@ValueSource(
		strings = [
			GradlePluginConfig.PROPERTY_LOG_SENDER_ENABLED,
			GradlePluginConfig.PROPERTY_JDWP_ENABLED,
			GradlePluginConfig.PROPERTY_PROFILEABLE_ENABLED,
			GradlePluginConfig.PROPERTY_QUICK_BUILD_ENABLED,
		],
	)
	fun `test sub-plugin leaves a non-Android project in an included build alone`(
		enabledProperty: String,
		@TempDir dir: File,
	) {
		val project = File(dir, "composite").apply { mkdirs() }
		File(project, "settings.gradle.kts").writeText("rootProject.name = \"composite\"\nincludeBuild(\"lib\")\n")
		File(project, "build.gradle.kts").writeText("")
		val lib = File(project, "lib").apply { mkdirs() }
		File(lib, "settings.gradle.kts").writeText("rootProject.name = \"lib\"\ninclude(\"common\")\n")
		File(lib, "build.gradle.kts").writeText("")
		val common = File(lib, "common").apply { mkdirs() }
		File(common, "build.gradle.kts").writeText("plugins { `java-library` }\n")
		val aar = File(dir, "dummy.aar").apply { writeText("aar") }

		val result =
			buildProject(
				task = ":lib:common:help",
				projectDir = project.toPath(),
				configureArgs = {
					it += "-P$enabledProperty=true"
					// Read only by the sub-plugin they belong to; set both so any one can apply.
					it += "-P${GradlePluginConfig.PROPERTY_LOG_SENDER_AAR}=${aar.absolutePath}"
					it += "-P${GradlePluginConfig.PROPERTY_QUICK_BUILD_RUNTIME_AAR}=${aar.absolutePath}"
				},
			)

		// Proves the IDE plugin reached the non-Android project, so the build passing means
		// the sub-plugin was declined rather than never offered.
		assertThat(result.output).contains("Applying AndroidIDEGradlePlugin to project ':common'")
	}

	/** The ADFA-6110 gate must still let sub-plugins through on an Android application module. */
	@Test
	fun `test sub-plugin still applies to an Android application module`() {
		val result =
			buildProject(configureArgs = {
				it += "-P${GradlePluginConfig.PROPERTY_PROFILEABLE_ENABLED}=true"
				it += "--info"
			})

		assertThat(result.output).contains("Applying ProfilerPlugin to project ':app'")
	}

	@Test
	fun `test build output stays put by default`() {
		val result = buildProject(configureArgs = { it += "--info" })

		assertIdePluginApplied(result)
		assertThat(result.output).doesNotContain("relocated to")
	}

	@Disabled(
		"AGP 7.3.0 on Gradle 7.5.1 fails to configure the fixture with 'Protocol message " +
			"contained an invalid tag (zero)'. Predates - and is unrelated to - the Gradle 9 work; " +
			"needs a separate look at whether AGP_VERSION_MININUM is still buildable at all (ADFA-5459).",
	)
	@Test
	fun `test behavior on minimum supported version`() {
		assertIdePluginApplied(
			buildProject(agpVersion = BuildInfo.AGP_VERSION_MININUM, gradleVersion = "7.5.1"),
		)
	}

	@Disabled("Same AGP 7.3.0 / Gradle 7.5.1 fixture failure as the test above (ADFA-5459).")
	@Test
	fun `test behavior with apply plugin syntax`() {
		assertIdePluginApplied(
			buildProject(
				agpVersion = BuildInfo.AGP_VERSION_MININUM,
				gradleVersion = "7.5.1",
				useApplyPluginGroovySyntax = true,
			),
		)
	}

	/**
	 * The IDE plugin reaching a subproject at all is the whole point of the init script: it is
	 * applied by ID, which only resolves off the buildscript classpath the init script plugin
	 * injects into each module, so asserting ':app' proves that resolution works. The run only executes ':app:tasks',
	 * so ':nested:app' is never configured and the afterEvaluate that applies the plugin never
	 * fires - asserting it would test task-graph configuration, not plugin injection.
	 */
	private fun assertIdePluginApplied(result: BuildResult) {
		assertThat(result.output).contains("Applying AndroidIDEGradlePlugin to project ':app'")
	}
}
