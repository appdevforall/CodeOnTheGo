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

import com.itsaky.androidide.buildinfo.BuildInfo
import com.itsaky.androidide.tooling.api.GradlePluginConfig.PROPERTY_BUILD_OUTPUT_DIR
import org.adfa.constants.COGO_GRADLE_PLUGIN_JAR_NAME
import org.adfa.constants.COGO_GRADLE_PLUGIN_PATH
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.invocation.Gradle
import org.gradle.api.logging.Logging
import java.io.File
import java.net.URLClassLoader

const val MAX_LOGFILE_COUNT = 2

/**
 * Plugin for the AndroidIDE's Gradle Init Script.
 *
 * @author Akash Yadav
 */
class AndroidIDEInitScriptPlugin : Plugin<Gradle> {
	companion object {
		private val logger = Logging.getLogger(AndroidIDEInitScriptPlugin::class.java)

		/**
		 * Picks what to put on each module's buildscript classpath so the module can resolve
		 * [BuildInfo.PACKAGE_NAME] by plugin ID: an init script's own classpath does NOT reach
		 * project plugin resolution, so this injection is the sole mechanism that makes
		 * `pluginManager.apply(id)` work in [injectPluginIntoModules]. Prefers the jar the IDE
		 * ships, else whatever the init script was loaded from; empty fails loud, since a missing
		 * path is a silent no-op.
		 */
		internal fun resolvePluginClasspath(
			bundledJar: File,
			initScriptClasspath: List<File>,
		): List<File> {
			if (bundledJar.isFile) {
				return listOf(bundledJar)
			}

			val fallback = initScriptClasspath.filter(File::exists)
			if (fallback.isNotEmpty()) {
				return fallback
			}

			throw GradleException(
				"Cannot inject the '${BuildInfo.PACKAGE_NAME}' plugin: no plugin jar at " +
					"'${bundledJar.absolutePath}' and the init script classpath is empty.",
			)
		}

		/**
		 * Puts [classpath] on the buildscript classpath of each module that has a build file, and
		 * applies the plugin to that module by ID once it is evaluated.
		 *
		 * Not on the root buildscript: the templates load the Android Gradle plugin there
		 * (`apply false` in the root build file), and Gradle keys every artifact transform on the
		 * classpath of the classloader that loaded it. With the plugin jar on the root classpath,
		 * every change to the jar (any IDE update that changes this plugin) gave every library a
		 * new transform key, so each project transformed all its libraries again: on a Galaxy J7,
		 * 880 new entries (68 MB) and a clean build of 10 minutes instead of 3 (ADFA-7432). A
		 * module's classloader is a child of the root's, so the plugin still sees the Android
		 * Gradle plugin's classes, and the root classloader no longer changes with the jar.
		 */
		internal fun injectPluginIntoModules(
			rootProject: Project,
			classpath: List<File>,
		) {
			rootProject.subprojects { sub ->
				if (!sub.buildFile.exists()) {
					// For subproject ':nested:module',
					// ':nested' is represented as a 'Project', but it may or may not have a buildscript file
					// if the project doesn't have a buildscript, then the plugins should not be applied
					return@subprojects
				}

				sub.buildscript.dependencies.add("classpath", sub.files(classpath))
				sub.afterEvaluate {
					logger.info("Trying to apply plugin '${BuildInfo.PACKAGE_NAME}' to project '${sub.path}'")
					sub.pluginManager.apply(BuildInfo.PACKAGE_NAME)
				}
			}
		}
	}

	override fun apply(target: Gradle) {
		removeDaemonLogs(target)
		redirectBuildOutput(target)

		target.beforeSettings { settings ->
			settings.addLocalMavenRepoToBuildscript(logger)
		}

		target.beforeProject { project ->
			project.addLocalMavenRepoToBuildscript(logger)
		}

		target.settingsEvaluated { settings ->
			settings.pluginManager.apply(COTGSettingsPlugin::class.java)
		}

		target.projectsLoaded { gradle ->
			val classpath =
				resolvePluginClasspath(
					File(COGO_GRADLE_PLUGIN_PATH, COGO_GRADLE_PLUGIN_JAR_NAME),
					initScriptClasspath(),
				)
			logger.info("Injecting plugin classpath into each module's buildscript: {}", classpath)
			injectPluginIntoModules(gradle.rootProject, classpath)
		}
	}

	/** The files this plugin itself was loaded from, i.e. the init script's classpath. */
	private fun initScriptClasspath(): List<File> {
		val loader = javaClass.classLoader as? URLClassLoader ?: return emptyList()
		return loader.urLs.mapNotNull { url -> runCatching { File(url.toURI()) }.getOrNull() }
	}

	/**
	 * Points every project's build directory into the directory the IDE passed as
	 * [PROPERTY_BUILD_OUTPUT_DIR], off the FUSE-backed project folder (ADFA-4930). `beforeProject`
	 * runs before any build script, so AGP, Kotlin and the IDE's own plugins all see the new
	 * location. Without the property, Gradle's default stays.
	 *
	 * The property is read from the root build: Gradle copies project properties into `buildSrc`'s
	 * start parameters but not into an included build's, which would otherwise keep its output in
	 * the project folder.
	 */
	private fun redirectBuildOutput(gradle: Gradle) {
		val rootBuild = generateSequence(gradle) { it.parent }.last()
		val outputDir = rootBuild.startParameter.projectProperties[PROPERTY_BUILD_OUTPUT_DIR]
		if (outputDir.isNullOrBlank()) return

		val root = File(outputDir)
		val isNestedBuild = gradle.parent != null
		gradle.beforeProject { project ->
			val buildDir = BuildOutputRedirect.buildDirFor(root, isNestedBuild, project.rootDir, project.path)
			project.layout.buildDirectory.set(buildDir)
			logger.info("Build directory of project '{}' relocated to {}", project.path, buildDir)
		}
	}

	private fun removeDaemonLogs(gradle: Gradle) {
		val gradleUserHomeDir = gradle.gradleUserHomeDir
		val currentGradleVersion = gradle.gradleVersion
		val logsDir = File(gradleUserHomeDir, "daemon/$currentGradleVersion")

		if (logsDir.exists() && logsDir.isDirectory) {
			logger.lifecycle("Code On the Go clean logs of gradle ($currentGradleVersion) task running....")

			logsDir
				.listFiles()
				?.filter { it.isFile && it.name.endsWith(".log") }
				?.sortedByDescending { it.lastModified() }
				?.drop(MAX_LOGFILE_COUNT)
				?.forEach { logFile ->
					logger.lifecycle("deleting log: ${logFile.name}")
					logFile.delete()
				}
		} else {
			logger.lifecycle(
				"No deletions made, number of log files does not" +
					" exceed ($MAX_LOGFILE_COUNT) for gradle ($currentGradleVersion).",
			)
		}
	}
}
