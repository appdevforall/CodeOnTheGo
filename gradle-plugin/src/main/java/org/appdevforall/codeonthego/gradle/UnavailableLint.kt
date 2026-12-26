package org.appdevforall.codeonthego.gradle

import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.invocation.Gradle
import org.gradle.api.logging.Logger

internal const val LINT_UNAVAILABLE_MESSAGE =
	"Code On The Go: Android lint was skipped. Its libraries are not included in Code On The Go " +
		"and could not be downloaded. To run lint, connect to the internet and build again with " +
		"offline mode turned off."

private const val AGP_LINT_PACKAGE = "com.android.build.gradle.internal.lint."
private const val AGP_EXTRACT_ANNOTATIONS = "com.android.build.gradle.tasks.ExtractAnnotations"

/**
 * Skips AGP's lint tasks, with a message, when lint's own libraries cannot be resolved. The IDE
 * does not ship them (ADFA-7805), and `build`, `check` and release builds run lint too, so an
 * offline build would otherwise fail in all of them. Whoever can download lint keeps it.
 *
 * A library module's annotation extraction loads lint too, so building an AAR would fail as well.
 * It is skipped without the message, since the user did not ask for lint: the AAR then lacks
 * `annotations.zip`, which only lint and the editor read, to check `@IntDef` and similar arguments.
 *
 * Decided once the task graph is known, so a build without lint tasks resolves nothing. Covers
 * every project, the root one included: a Code On The Go plugin's app module is its root project.
 * A build that skips lint is left out of the configuration cache: storing it fails on the missing
 * libraries, and a cached skip would outlive the lost connection.
 */
internal fun Gradle.skipLintWhenUnavailable(logger: Logger) {
	taskGraph.whenReady { graph ->
		val lintTasks = graph.allTasks.filter { it.isAgpLintTask() }
		val annotationTasks = graph.allTasks.filter { it.isAgpAnnotationExtraction() }
		val tasks = lintTasks + annotationTasks
		if (tasks.mapNotNull { it.lintToolClasspath() }.all { it.isResolvable() }) return@whenReady

		if (lintTasks.isNotEmpty()) logger.warn(LINT_UNAVAILABLE_MESSAGE)
		lintTasks.forEach { it.enabled = false }
		annotationTasks.forEach { it.skipAnnotationExtraction() }
		tasks.forEach { it.notCompatibleWithConfigurationCache("Android lint is not available") }
	}
}

internal fun Task.isAgpLintTask(): Boolean = isInstanceOfClass { it.startsWith(AGP_LINT_PACKAGE) }

internal fun Task.isAgpAnnotationExtraction(): Boolean = isInstanceOfClass { it == AGP_EXTRACT_ANNOTATIONS }

private fun Task.isInstanceOfClass(matches: (String) -> Boolean): Boolean =
	generateSequence<Class<*>>(javaClass) { it.superclass }.any { matches(it.name) }

/**
 * Skips this task, but leaves the empty list of annotation classes to strip that AGP's next task
 * requires. Also deletes an `annotations.zip` from an earlier build with lint: Gradle keeps a skipped
 * task's outputs, so the AAR would describe old sources. A condition rather than an action: Gradle
 * checks it before it resolves the task's inputs.
 */
internal fun Task.skipAnnotationExtraction() {
	val typedefFile = javaClass.getMethod("getTypedefFile").invoke(this) as RegularFileProperty
	val annotationsZip = javaClass.getMethod("getOutput").invoke(this) as RegularFileProperty
	setOnlyIf("Android lint is available") {
		annotationsZip.get().asFile.delete()
		typedefFile.get().asFile.run {
			parentFile.mkdirs()
			writeText("")
		}
		false
	}
}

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
