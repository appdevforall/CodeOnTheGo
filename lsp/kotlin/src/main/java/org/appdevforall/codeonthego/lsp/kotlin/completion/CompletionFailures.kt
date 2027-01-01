package org.appdevforall.codeonthego.lsp.kotlin.completion

import androidx.annotation.VisibleForTesting
import io.sentry.Sentry
import org.appdevforall.codeonthego.lsp.kotlin.compiler.index.isMissingClasspathFile
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private val logger = LoggerFactory.getLogger("KotlinCompletions")

/** Bounds the memory [CompletionFailures] uses; a process that reaches it reports no further failures. */
private const val MAX_KNOWN_FAILURES = 64

private const val MAX_CAUSE_DEPTH = 32

/**
 * Runs [block] and returns its result, or null when it fails, so one bad source or symbol costs only
 * its own suggestions. Items [block] already added to a list stay there. Cancellation is rethrown, and
 * so is [OutOfMemoryError]: carrying on with the other sources would only allocate more.
 *
 * @param source What [block] collects, for the log and the report.
 */
internal inline fun <R> isolateFailure(
	source: String,
	block: () -> R,
): R? =
	try {
		block()
	} catch (e: Throwable) {
		if (e.isCancellation() || e is OutOfMemoryError) throw e
		// A cancelled request can also fail with another type, e.g. on interrupted I/O.
		abortIfCancelled()
		CompletionFailures.record(source, e)
		null
	}

/**
 * Logs and reports completion failures, each distinct one once per process: completion runs on every
 * keystroke, so a lasting failure would otherwise flood both GlitchTip and its breadcrumbs.
 */
internal object CompletionFailures {
	private val known: MutableSet<String> = ConcurrentHashMap.newKeySet()

	fun record(
		source: String,
		error: Throwable,
	) {
		val key = keyOf(source, error)
		// Without the throwable below: the IDE logger formats its whole stack trace, on every keystroke.
		if (key in known) {
			logger.debug("Completion source '{}' failed again: {}", source, error.javaClass.name)
			return
		}
		if (known.size >= MAX_KNOWN_FAILURES) {
			logger.debug("Completion source '{}' failed, not reported, the limit is reached: {}", source, error.javaClass.name)
			return
		}
		if (!known.add(key)) return

		if (error.isMissingClasspathFile()) {
			// Expected while a build replaces a dependency JAR; see isMissingClasspathFile.
			logger.warn("Completion source '{}' failed: a file is gone", source, error)
			return
		}

		logger.error("Completion source '{}' failed", source, error)
		Sentry.captureException(error) { scope -> scope.setTag("completionSource", source) }
	}

	@VisibleForTesting
	fun reset() = known.clear()

	/** Includes the root cause, because FIR wraps unrelated failures in the same exception type. */
	private fun keyOf(
		source: String,
		error: Throwable,
	): String {
		val root = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).last()
		// A stack overflow ends in whichever frame the stack ran out in, a different one each time.
		val frame = if (root is StackOverflowError) null else root.stackTrace.firstOrNull()
		return "$source|${error.javaClass.name}|${root.javaClass.name}|$frame"
	}
}
