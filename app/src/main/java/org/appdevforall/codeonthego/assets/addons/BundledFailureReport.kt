package org.appdevforall.codeonthego.assets.addons

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.utils.TrackedFlashbar
import org.slf4j.LoggerFactory
import java.io.File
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
 * If the caller's scope ends first - the screen went away, say recreated by a font scale change, or
 * another screen covered it - the bar is taken away, the failures stay unreported, and the next
 * report shows them again. Destroying an activity fires no dismiss callback, so only the user or the
 * scope ends the wait. A failure recorded while the bar is up is not marked: it was not on the bar.
 */
suspend fun FailureLog.reportFailures(
	io: CoroutineContext = Dispatchers.IO,
	show: (List<BundledPluginFailure>) -> TrackedFlashbar?,
) = listOf(this).reportFailures(io, show)

/**
 * The records the error bar reports from, in the order Dismiss marks them. [BundledAddonsRecord] comes
 * first: [PluginLoadFailureRecord.recordLoad] moves failures out of it, and marked in this order a
 * Dismiss during that move is never lost. Reads the disk: call off the main thread.
 */
fun addonFailureLogs(filesDir: File): List<FailureLog> =
	listOf(BundledAddonsRecord.inFilesDir(filesDir), PluginLoadFailureRecord.inFilesDir(filesDir))

/**
 * As the single-log [reportFailures], for the failures of every log on one bar. A failure in two logs
 * (a bundled plugin's load failure, before [PluginLoadFailureRecord.recordLoad] moves it) is listed
 * once and marked in both.
 */
suspend fun List<FailureLog>.reportFailures(
	io: CoroutineContext = Dispatchers.IO,
	show: (List<BundledPluginFailure>) -> TrackedFlashbar?,
) {
	val failures =
		withContext(io) {
			flatMap { log ->
				fileOrNull("Could not read failures from {}", log.javaClass.simpleName) { log.unreportedFailures() }.orEmpty()
			}.distinctBy { it.pluginId to it.message }
		}
	if (failures.isEmpty()) return
	val bar = show(failures) ?: return
	val byDismissButton =
		try {
			bar.awaitDismissed()
		} catch (e: CancellationException) {
			try {
				// The user tapped Dismiss, then left the screen before the bar finished going.
				if (bar.dismissedByButton()) markReported(io, failures)
			} finally {
				// A covered screen keeps its bar up behind the screen on top (ADFA-7383, device check),
				// so take it away even if marking failed with a bug.
				bar.dismiss()
			}
			throw e
		}
	if (byDismissButton) markReported(io, failures)
}

/** Records the user's dismissal even if the screen goes away now. */
private suspend fun List<FailureLog>.markReported(
	io: CoroutineContext,
	failures: List<BundledPluginFailure>,
) = withContext(NonCancellable + io) {
	forEach { log ->
		fileOrNull("Could not mark failures reported in {}", log.javaClass.simpleName) { log.markReported(failures) }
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
