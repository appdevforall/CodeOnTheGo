package org.appdevforall.codeonthego.assets.addons

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.utils.TrackedFlashbar
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.coroutines.CoroutineContext

private val logger = LoggerFactory.getLogger("BundledFailureReport")

/**
 * Shows the failures the user has not been told about with [show], and marks them reported only once
 * the user dismisses the bar with its Dismiss button. Until then this suspends, so a caller that runs
 * one report at a time shows no second bar while one is up. A tap on the bar or a swipe, which the
 * touch-dismiss experiment allows and which can happen by accident, closes it but leaves the
 * failures unreported, so the next report shows them again.
 *
 * If the caller's scope ends first - the screen went away, say recreated by a font scale change - the
 * failures stay unreported and the next report shows them again. Destroying an activity fires no
 * dismiss callback, so only the user ends the wait. A failure recorded while the bar is up is not
 * marked: it was not on the bar.
 */
suspend fun BundledAddonsRecord.reportFailures(
	io: CoroutineContext = Dispatchers.IO,
	show: (List<BundledPluginFailure>) -> TrackedFlashbar?,
) {
	val failures =
		withContext(io) {
			fileOrNull("Could not read failures from {}", BundledAddonsRecord.FILE_NAME) { unreportedFailures() }.orEmpty()
		}
	if (failures.isEmpty()) return
	val bar = show(failures) ?: return
	if (!bar.awaitDismissed()) return
	// The user dismissed the bar: record that even if the screen goes away now.
	withContext(NonCancellable + io) {
		fileOrNull("Could not mark failures reported in {}", BundledAddonsRecord.FILE_NAME) { markReported(failures) }
	}
}

/**
 * Runs [block], and logs [warning] and returns null on the file errors reading or writing a record
 * can raise. The caller falls back: no failures to show, or a report shown again next time. Anything
 * else is a bug and propagates.
 */
private inline fun <T> fileOrNull(
	warning: String,
	subject: Any,
	block: () -> T,
): T? =
	try {
		block()
	} catch (e: IOException) {
		logger.warn(warning, subject, e)
		null
	} catch (e: SecurityException) {
		logger.warn(warning, subject, e)
		null
	}
