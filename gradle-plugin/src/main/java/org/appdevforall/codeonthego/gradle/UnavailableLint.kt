package org.appdevforall.codeonthego.gradle

import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.invocation.Gradle
import org.gradle.api.logging.Logger

internal const val LINT_UNAVAILABLE_MESSAGE =
	"Code On The Go: Android lint was skipped. Its libraries are not included in Code On The Go " +
		"and could not be downloaded. To run lint, connect to the internet and build again with " +
		"offline mode turned off."

private const val AGP_LINT_PACKAGE = "com.android.build.gradle.internal.lint."

/**
 * Skips AGP's lint tasks, with a message, when lint's own libraries cannot be resolved. The IDE
 * does not ship them (ADFA-7805), and `build`, `check` and release builds run lint too, so an
 * offline build would otherwise fail in all of them. Whoever can download lint keeps it.
 *
 * Decided once the task graph is known, so a build without lint tasks resolves nothing. Covers
 * every project, the root one included: a Code On The Go plugin's app module is its root project.
 * A build that skips lint is left out of the configuration cache: storing it fails on the missing
 * libraries, and a cached skip would outlive the lost connection.
 */
internal fun Gradle.skipLintWhenUnavailable(logger: Logger) {
	taskGraph.whenReady { graph ->
		val lintTasks = graph.allTasks.filter { it.isAgpLintTask() }
		val classpaths = lintTasks.mapNotNull { it.lintToolClasspath() }
		if (classpaths.all { it.isResolvable() }) return@whenReady

		logger.warn(LINT_UNAVAILABLE_MESSAGE)
		lintTasks.forEach {
			it.enabled = false
			it.notCompatibleWithConfigurationCache("Android lint is not available")
		}
	}
}

internal fun Task.isAgpLintTask(): Boolean =
	generateSequence<Class<*>>(javaClass) { it.superclass }.any { it.name.startsWith(AGP_LINT_PACKAGE) }

/**
 * The libraries this task loads lint from, or null for a task that only handles its reports. AGP's
 * `getLintTool().getClasspath()` is internal, so an AGP without it leaves the task as it is.
 */
internal fun Task.lintToolClasspath(): FileCollection? =
	runCatching {
		val lintTool = javaClass.getMethod("getLintTool").invoke(this)
		lintTool.javaClass.getMethod("getClasspath").invoke(lintTool) as FileCollection
	}.getOrNull()

internal fun FileCollection.isResolvable(): Boolean = runCatching { files }.isSuccess
