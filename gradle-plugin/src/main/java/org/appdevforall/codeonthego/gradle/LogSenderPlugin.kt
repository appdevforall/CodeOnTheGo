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

import com.android.build.api.component.analytics.AnalyticsEnabledApplicationVariant
import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.impl.ApplicationVariantImpl
import com.itsaky.androidide.buildinfo.BuildInfo
import org.appdevforall.codeonthego.tooling.api.GradlePluginConfig.PROPERTY_LOG_SENDER_AAR
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.logging.Logging
import org.gradle.util.GradleVersion
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Callable

/**
 * Plugin to manage LogSender in Android applications.
 *
 * @author Akash Yadav
 */

class LogSenderPlugin : Plugin<Project> {
	companion object {
		private val logger = Logging.getLogger(LogSenderPlugin::class.java)

		internal const val LOG_SENDER_NAMESPACE = "${BuildInfo.PACKAGE_NAME}.logsender"

		private val PROJECT_DEPENDENCY_PATH_SINCE = GradleVersion.version("8.11")
	}

	override fun apply(target: Project) {
		if (!target.plugins.hasPlugin(APP_PLUGIN)) {
			return
		}

		logger.info("Applying {} to project '${target.path}'", LogSenderPlugin::class.simpleName)

		if (target.isTestEnv) {
			logger.lifecycle("Applying {} to project '{}'", javaClass.simpleName, target.path)
		}

		val logsenderAar =
			target.findProperty(PROPERTY_LOG_SENDER_AAR)?.let { aarPath -> File(aarPath.toString()) }
				?: throw GradleException("LogSenderPlugin has been applied but no property '$PROPERTY_LOG_SENDER_AAR' is set")

		if (!logsenderAar.exists()) {
			throw FileNotFoundException("LogSender AAR file not found at '${logsenderAar.absolutePath}'")
		}

		if (!logsenderAar.isFile) {
			throw GradleException("LogSender AAR file at '${logsenderAar.absolutePath}' is not a file")
		}

		target.run {
			check(plugins.hasPlugin(APP_PLUGIN)) {
				"${javaClass.simpleName} can only be applied to Android application projects."
			}

			extensions.getByType(ApplicationAndroidComponentsExtension::class.java).apply {
				onDebuggableVariants { variant ->
					variant.withRuntimeConfiguration {
						logger.lifecycle(
							"Adding LogSender dependency to variant '{}' of project '{}'",
							variant.name,
							project.path,
						)
						logger.debug("Adding logsender dependency: {}", logsenderAar.absolutePath)

						val runtimeClasspath = this
						// Decided when the files are resolved, not here: AGP reads this
						// configuration's dependencies in this project's afterEvaluate, before a
						// LogSender project configured later has set its namespace.
						val logSenderFiles by lazy {
							if (runtimeClasspath.declaresLogSenderProject(project)) {
								// A second copy fails the manifest merge under AGP 9's
								// android.uniquePackageNames=true default. Hit when CoGo builds itself.
								logger.lifecycle(
									"Skipping LogSender AAR for variant '{}' of project '{}': already a project dependency",
									variant.name,
									project.path,
								)
								emptyList<File>()
							} else {
								listOf(logsenderAar)
							}
						}
						dependencies.add(project.dependencies.create(project.files(Callable { logSenderFiles })))
					}
				}
			}
		}
	}

	private fun Configuration.declaresLogSenderProject(project: Project): Boolean =
		allDependencies.withType(ProjectDependency::class.java).any { dependency ->
			project.project(dependency.projectPath()).hasLogSenderNamespace()
		}

	// getPath() arrived in Gradle 8.11 and getDependencyProject() was removed in 9.0, but user
	// projects still run Gradle versions older than 8.11. Reflection because this module
	// compiles against a Gradle API that no longer has getDependencyProject().
	private fun ProjectDependency.projectPath(): String =
		if (GradleVersion.current().baseVersion >= PROJECT_DEPENDENCY_PATH_SINCE) {
			path
		} else {
			(ProjectDependency::class.java.getMethod("getDependencyProject").invoke(this) as Project).path
		}

	private fun Project.hasLogSenderNamespace(): Boolean =
		extensions.findByType(LibraryExtension::class.java)?.namespace == LOG_SENDER_NAMESPACE
}

/**
 * The variant's runtime classpath configuration, or null for a variant type it does not recognize
 * (a wrapper a future AGP may add).
 */
internal fun ApplicationVariant.runtimeConfigurationOrNull(): Configuration? =
	when (this) {
		is ApplicationVariantImpl -> variantDependencies.runtimeClasspath
		is AnalyticsEnabledApplicationVariant -> delegate.runtimeConfigurationOrNull()
		else -> null
	}

/**
 * Runs [action] on the variant's runtime classpath configuration. Used by [LogSenderPlugin] and
 * [TargetRuntimePlugin], and does nothing for a variant type it does not recognize; the SQLite plugins use
 * [requireRuntimeConfiguration] instead.
 */
internal fun ApplicationVariant.withRuntimeConfiguration(action: Configuration.() -> Unit) {
	runtimeConfigurationOrNull()?.action()
}

/**
 * Like [withRuntimeConfiguration], but fails the build when the configuration cannot be reached. For
 * plugins that have already registered something that needs what [action] adds: skipping it would
 * build an app that throws NoClassDefFoundError on the device.
 */
internal fun ApplicationVariant.requireRuntimeConfiguration(action: Configuration.() -> Unit) {
	val configuration =
		runtimeConfigurationOrNull()
			?: throw GradleException(
				"Cannot reach the runtime classpath of variant '$name': its type ${javaClass.name} is not one this " +
					"plugin knows. The SQLite debugger cannot add its runtime dependencies to it, so the app would " +
					"fail at run time. Set cogo.sqliteDebugger=false in gradle.properties to build without it.",
			)
	configuration.action()
}
