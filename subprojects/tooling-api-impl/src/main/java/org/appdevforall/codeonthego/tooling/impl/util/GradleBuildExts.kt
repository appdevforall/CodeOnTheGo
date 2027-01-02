package org.appdevforall.codeonthego.tooling.impl.util

import org.appdevforall.codeonthego.tooling.api.messages.ClientGradleBuildConfig
import org.appdevforall.codeonthego.tooling.api.messages.GradleBuildParams
import org.appdevforall.codeonthego.tooling.impl.LoggingOutputStream
import org.appdevforall.codeonthego.tooling.impl.Main
import org.appdevforall.codeonthego.tooling.impl.progress.ForwardingProgressListener
import org.gradle.tooling.ConfigurableLauncher
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

private val logger = LoggerFactory.getLogger("GradleBuildExts")

/**
 * Configures this launcher's output, progress and arguments. [tasks] go into the argument list,
 * between the client's arguments and [buildParams]', as on a command line: a task option such as
 * `--tests` or `--rerun` binds to the task before it, and `forTasks` would leave it unbound.
 * When both configurations set `--max-workers`, which Gradle accepts only once, the smaller value is used.
 * Returns the progress listener it adds; call its [ForwardingProgressListener.flush] when the run ends.
 */
fun ConfigurableLauncher<*>.configureFrom(
	clientConfig: ClientGradleBuildConfig? = null,
	buildParams: GradleBuildParams? = null,
	tasks: List<String> = emptyList(),
): ForwardingProgressListener {
	logger.debug(
		"configuring build launcher: hasClientConfig={}, hasBuildParams: {}",
		clientConfig != null,
		buildParams != null,
	)

	val out = LoggingOutputStream()
	setStandardError(out)
	setStandardOutput(out)
	setStandardInput(ByteArrayInputStream("".toByteArray(StandardCharsets.UTF_8)))
	val progressListener = ForwardingProgressListener()
	addProgressListener(progressListener, Main.progressUpdateTypes())

	val (clientGradleArgs, gradleArgs) =
		withOneMaxWorkers(
			clientConfig
				?.buildParams
				?.gradleArgs
				.orEmpty()
				.filter(String::isNotBlank)
				.distinct(),
			buildParams?.gradleArgs.orEmpty().filter(String::isNotBlank),
		)

	if (clientConfig != null) {
		logger.debug("Client Gradle args: {}", clientGradleArgs)

		val clientJvmArgs = clientConfig.buildParams.jvmArgs.filter(String::isNotBlank)
		logger.debug("Client JVM args: {}", clientJvmArgs)

		addArguments(clientGradleArgs)
		addJvmArguments(clientJvmArgs)
	}

	addArguments(tasks.filter(String::isNotBlank))

	if (buildParams != null) {
		logger.debug("Build Gradle args: {}", gradleArgs)

		val jvmArgs = buildParams.jvmArgs.filter(String::isNotBlank)
		logger.debug("Build JVM args: {}", jvmArgs)

		addArguments(gradleArgs)
		addJvmArguments(jvmArgs)
	}

	return progressListener
}

private const val MAX_WORKERS = "--max-workers"

private fun withOneMaxWorkers(
	clientArgs: List<String>,
	buildArgs: List<String>,
): Pair<List<String>, List<String>> {
	val clientLimit = clientArgs.firstNotNullOfOrNull { it.maxWorkersValue() } ?: return clientArgs to buildArgs
	val index = buildArgs.indexOfFirst { it == MAX_WORKERS || it.startsWith("$MAX_WORKERS=") }
	if (index < 0) return clientArgs to buildArgs

	val isTwoTokens = buildArgs[index] == MAX_WORKERS
	val requested = (if (isTwoTokens) buildArgs.getOrNull(index + 1) else buildArgs[index].substringAfter('='))?.toIntOrNull()
	val otherClientArgs = clientArgs.filter { it.maxWorkersValue() == null }
	// Not a number: Gradle's own error about the caller's option is the useful one.
	if (requested == null) return otherClientArgs to buildArgs

	val otherBuildArgs = buildArgs.filterIndexed { i, _ -> i != index && !(isTwoTokens && i == index + 1) }
	return (otherClientArgs + "$MAX_WORKERS=${minOf(clientLimit, requested)}") to otherBuildArgs
}

private fun String.maxWorkersValue(): Int? = takeIf { it.startsWith("$MAX_WORKERS=") }?.substringAfter('=')?.toIntOrNull()
