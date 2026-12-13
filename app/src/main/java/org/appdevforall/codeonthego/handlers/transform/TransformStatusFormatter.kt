package org.appdevforall.codeonthego.handlers.transform

import java.text.NumberFormat
import java.util.Locale

/** The status line's words (ADFA-7442), from strings.xml in the app. */
interface TransformStatusStrings {
	fun done(count: String): String

	fun ofTotal(
		count: String,
		total: String,
	): String

	fun elapsed(time: String): String

	fun minutesLeft(minutes: Int): String

	fun almostDone(): String

	fun line(
		progress: String,
		detail: String,
	): String
}

/** The status line during library transforms (ADFA-7442). "of about" shows only while the count is at most the total. */
class TransformStatusFormatter(
	private val strings: TransformStatusStrings,
	private val locale: Locale,
) {
	private val numbers = NumberFormat.getIntegerInstance(locale)

	fun format(
		count: Int,
		expectedTotal: Int?,
		elapsedMs: Long,
		timeLeft: TimeLeft,
	): String {
		val countText = numbers.format(count.toLong())
		if (expectedTotal == null || expectedTotal <= 0 || count > expectedTotal) {
			return strings.line(strings.done(countText), strings.elapsed(elapsed(elapsedMs)))
		}
		val detail =
			when (timeLeft) {
				TimeLeft.Hidden -> strings.elapsed(elapsed(elapsedMs))
				is TimeLeft.Minutes -> strings.minutesLeft(timeLeft.minutes)
				TimeLeft.AlmostDone -> strings.almostDone()
			}
		return strings.line(strings.ofTotal(countText, numbers.format(expectedTotal.toLong())), detail)
	}

	/** m:ss, or h:mm:ss from an hour on. */
	private fun elapsed(elapsedMs: Long): String {
		val seconds = elapsedMs.coerceAtLeast(0L) / 1_000L
		val h = seconds / 3_600L
		val m = seconds % 3_600L / 60L
		val s = seconds % 60L
		return if (h > 0L) String.format(locale, "%d:%02d:%02d", h, m, s) else String.format(locale, "%d:%02d", m, s)
	}
}
