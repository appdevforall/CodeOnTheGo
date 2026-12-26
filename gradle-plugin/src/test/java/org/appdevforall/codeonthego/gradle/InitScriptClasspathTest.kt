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

package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.buildinfo.BuildInfo
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Checks for the buildscript classpath the init script plugin injects into each module. That
 * injection is the only thing that lets a module resolve the IDE plugin by ID, and
 * injecting a non-existent path is a silent Gradle no-op, so getting this wrong shows up
 * much later as `Plugin with id '...' not found`.
 */
class InitScriptClasspathTest {
	@Test
	fun `uses the bundled jar when the IDE has one`(
		@TempDir dir: File,
	) {
		val bundled = File(dir, "cogo-plugin.jar").apply { writeText("jar") }
		val other = File(dir, "from-init-script.jar").apply { writeText("jar") }

		val resolved = AndroidIDEInitScriptPlugin.resolvePluginClasspath(bundled, listOf(other))

		assertThat(resolved).containsExactly(bundled)
	}

	@Test
	fun `falls back to the init script classpath when the bundled jar is missing`(
		@TempDir dir: File,
	) {
		val missing = File(dir, "does-not-exist.jar")
		val a = File(dir, "a.jar").apply { writeText("jar") }
		val b = File(dir, "classes").apply { mkdirs() }

		val resolved = AndroidIDEInitScriptPlugin.resolvePluginClasspath(missing, listOf(a, b))

		assertThat(resolved).containsExactly(a, b).inOrder()
	}

	@Test
	fun `drops init script classpath entries that do not exist`(
		@TempDir dir: File,
	) {
		val missing = File(dir, "does-not-exist.jar")
		val real = File(dir, "real.jar").apply { writeText("jar") }
		val ghost = File(dir, "ghost.jar")

		val resolved =
			AndroidIDEInitScriptPlugin.resolvePluginClasspath(missing, listOf(ghost, real))

		assertThat(resolved).containsExactly(real)
	}

	@Test
	fun `a directory is not mistaken for the bundled jar`(
		@TempDir dir: File,
	) {
		// isFile, not exists: a directory at the jar path must not be injected as the plugin.
		val bundledAsDir = File(dir, "cogo-plugin.jar").apply { mkdirs() }
		val fallback = File(dir, "a.jar").apply { writeText("jar") }

		val resolved =
			AndroidIDEInitScriptPlugin.resolvePluginClasspath(bundledAsDir, listOf(fallback))

		assertThat(resolved).containsExactly(fallback)
	}

	@Test
	fun `fails loud when there is nothing to inject`(
		@TempDir dir: File,
	) {
		val missing = File(dir, "does-not-exist.jar")

		val error =
			assertThrows<GradleException> {
				AndroidIDEInitScriptPlugin.resolvePluginClasspath(missing, emptyList())
			}

		assertThat(error).hasMessageThat().contains(BuildInfo.PACKAGE_NAME)
		assertThat(error).hasMessageThat().contains(missing.absolutePath)
	}

	@Test
	fun `puts the plugin on each module's buildscript, not the root's`(
		@TempDir dir: File,
	) {
		val jar = File(dir, "cogo-plugin.jar").apply { writeText("jar") }
		val root = rootProject(dir)
		val app = module(root, "app", withBuildFile = true)
		val lib = module(root, "lib", withBuildFile = true)

		AndroidIDEInitScriptPlugin.injectPluginIntoModules(root, listOf(jar))

		// The root classloader loads the Android Gradle plugin (`apply false` in the templates'
		// root build file); a jar there re-keys every library's transforms (ADFA-7432).
		assertThat(buildscriptFiles(root)).isEmpty()
		assertThat(buildscriptFiles(app)).containsExactly(jar)
		assertThat(buildscriptFiles(lib)).containsExactly(jar)
	}

	@Test
	fun `skips a module without a build file`(
		@TempDir dir: File,
	) {
		val jar = File(dir, "cogo-plugin.jar").apply { writeText("jar") }
		val root = rootProject(dir)
		val nested = module(root, "nested", withBuildFile = false)
		val nestedApp = module(nested, "app", withBuildFile = true)

		AndroidIDEInitScriptPlugin.injectPluginIntoModules(root, listOf(jar))

		assertThat(buildscriptFiles(nested)).isEmpty()
		assertThat(buildscriptFiles(nestedApp)).containsExactly(jar)
	}

	private fun rootProject(dir: File): Project =
		ProjectBuilder
			.builder()
			.withProjectDir(File(dir, "root"))
			.withName("root")
			.build()

	private fun module(
		parent: Project,
		name: String,
		withBuildFile: Boolean,
	): Project {
		val projectDir = File(parent.projectDir, name).apply { mkdirs() }
		if (withBuildFile) {
			File(projectDir, "build.gradle").writeText("")
		}
		return ProjectBuilder
			.builder()
			.withParent(parent)
			.withProjectDir(projectDir)
			.withName(name)
			.build()
	}

	/** The files declared on [project]'s buildscript classpath, without resolving anything. */
	private fun buildscriptFiles(project: Project): List<File> =
		project.buildscript.configurations
			.getByName("classpath")
			.dependencies
			.filterIsInstance<FileCollectionDependency>()
			.flatMap { it.files.files }
}
