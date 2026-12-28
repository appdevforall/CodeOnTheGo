package org.appdevforall.codeonthego.gradle

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.invocation.Gradle
import org.gradle.api.logging.Logger
import org.gradle.internal.exceptions.MultiCauseException
import java.io.IOException

internal const val LINT_UNAVAILABLE_MESSAGE =
	"Code On The Go: Android lint was skipped. Its libraries are not included in Code On The Go " +
		"and could not be downloaded. To run lint, connect to the internet and build again with " +
		"offline mode turned off."

internal const val LINT_REFUSED_MESSAGE =
	"Code On The Go: Android lint was skipped. Its libraries are not included in Code On The Go " +
		"and a server refused to send them. A network filter, or wrong credentials for a " +
		"repository, can cause this. "

private const val AGP_LINT_PACKAGE = "com.android.build.gradle.internal.lint."
private const val AGP_EXTRACT_ANNOTATIONS = "com.android.build.gradle.tasks.ExtractAnnotations"
private const val GRADLE_HTTP_ERROR = "org.gradle.internal.resource.transport.http.HttpErrorStatusCodeException"
private val REMOTE_URL = Regex("""(?<!\bfile)://(\S*?)('?\.?)(?=\s|$)""")
private val URL_WITH_CLEAR_HOST = Regex("""(?:[^/?#@]*@)?([^/?#@]+)(?:[/?#][^@]*)?""")

/**
 * Skips AGP's lint tasks, with a message, when lint's own libraries cannot be downloaded. The IDE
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
		val failure = tasks.firstNotNullOfOrNull { it.lintDownloadFailure() } ?: return@whenReady

		if (logger.isInfoEnabled) {
			logger.info("Android lint is not available: {}", failure.stackTraceToString().withoutUrlSecrets())
		}
		if (lintTasks.isNotEmpty()) logger.warn(failure.lintSkippedMessage())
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
	// Not setOnlyIf(String, Spec): Gradle 7.4, which AGP 7.3 can run on, does not have it.
	setOnlyIf {
		annotationsZip.get().asFile.delete()
		typedefFile.get().asFile.run {
			parentFile.mkdirs()
			writeText("")
		}
		false
	}
}

/**
 * Why the libraries this task loads lint from cannot be downloaded, or null. Null also for any other
 * failure, such as a lint version that does not exist: the task then runs, and fails with Gradle's
 * own message. Resolves copies, since AGP warns about resolving its configuration this early, and
 * fails if `android.dependencyResolutionAtConfigurationTime.disallow` is set.
 */
internal fun Task.lintDownloadFailure(): Throwable? =
	lintToolConfigurations().firstNotNullOfOrNull { configuration ->
		runCatching { project.detachedCopy(configuration).files }
			.exceptionOrNull()
			?.takeIf { it.isDownloadFailure(project.gradle.startParameter.isOffline) }
	}

/**
 * With the attributes AGP sets on [original], and the versions and exclusions a project sets on it,
 * often through `configurations.all`. A detached configuration gets none of them. Not
 * `original.copyRecursive()`: it also copies AGP's listener that rejects resolving this early.
 */
internal fun Project.detachedCopy(original: Configuration): Configuration =
	configurations.detachedConfiguration(*original.allDependencies.toTypedArray()).apply {
		original.attributes.keySet().forEach { attributes.copy(it, original.attributes) }
		dependencyConstraints.addAll(original.allDependencyConstraints)
		resolutionStrategy.setForcedModules(original.resolutionStrategy.forcedModules)
		original.excludeRules.forEach { rule ->
			exclude(listOf("group" to rule.group, "module" to rule.module).filter { it.second != null }.toMap())
		}
	}

private fun <T : Any> AttributeContainer.copy(
	key: Attribute<T>,
	from: AttributeContainer,
) {
	from.getAttribute(key)?.let { attribute(key, it) }
}

/**
 * Empty for a task that only handles lint's reports. AGP's `getLintTool().getClasspath()` is
 * internal, so an AGP without it leaves the task as it is.
 */
internal fun Task.lintToolConfigurations(): List<Configuration> =
	runCatching {
		val lintTool = javaClass.getMethod("getLintTool").invoke(this)
		val classpath = lintTool.javaClass.getMethod("getClasspath").invoke(lintTool) as ConfigurableFileCollection
		classpath.from.filterIsInstance<Configuration>()
	}.getOrDefault(emptyList())

/**
 * Offline, Gradle reports every library it does not have the same way, whatever the reason. Online,
 * no connection counts, and so does an HTTP error, such as a network filter sends. Gradle reports a
 * library that does not exist (404) as neither. A 401 counts too: with lint shipped, a project whose
 * credentials had expired still built.
 */
internal fun Throwable.isDownloadFailure(offline: Boolean): Boolean =
	offline || findCause { it is IOException || it.isRefusedDownload() } != null

/**
 * Names the server's answer, if there is one: the user may be online already. The build output
 * can be shared, so the address goes in without its secrets.
 */
internal fun Throwable.lintSkippedMessage(): String {
	val refused = findCause { it.isRefusedDownload() } ?: return LINT_UNAVAILABLE_MESSAGE
	return LINT_REFUSED_MESSAGE + refused.message?.withoutUrlSecrets()
}

/**
 * Names only the server of each remote address: a user name, password, path or query can hold a
 * secret. If an `@` makes it unclear where the server's name starts, such as in a password with a
 * `/`, names nothing. Gradle writes an address as `'<address>'.`, and that ending stays.
 */
internal fun String.withoutUrlSecrets(): String =
	replace(REMOTE_URL) { url ->
		val (address, ending) = url.destructured
		val host = URL_WITH_CLEAR_HOST.matchEntire(address)?.groupValues?.get(1) ?: "..."
		"://$host$ending"
	}

private fun Throwable.isRefusedDownload(): Boolean = javaClass.name == GRADLE_HTTP_ERROR

private fun Throwable.findCause(matches: (Throwable) -> Boolean): Throwable? {
	if (matches(this)) return this
	val causes = (this as? MultiCauseException)?.causes ?: listOfNotNull(cause)
	return causes.firstNotNullOfOrNull { it.findCause(matches) }
}
