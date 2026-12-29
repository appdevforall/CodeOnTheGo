package org.appdevforall.codeonthego.handlers.transform

import android.content.Context
import org.appdevforall.codeonthego.resources.R

class ResourceTransformStatusStrings(
	private val context: Context,
) : TransformStatusStrings {
	override fun done(count: String): String = context.getString(R.string.transform_progress_done, count)

	override fun ofTotal(
		count: String,
		total: String,
	): String = context.getString(R.string.transform_progress_of_total, count, total)

	override fun elapsed(time: String): String = context.getString(R.string.transform_elapsed, time)

	override fun firstRun(time: String): String = context.getString(R.string.transform_first_run, time)

	override fun minutesLeft(minutes: Int): String = context.resources.getQuantityString(R.plurals.transform_minutes_left, minutes, minutes)

	override fun almostDone(): String = context.getString(R.string.transform_almost_done)

	override fun line(
		progress: String,
		detail: String,
	): String = context.getString(R.string.transform_status_line, progress, detail)
}
